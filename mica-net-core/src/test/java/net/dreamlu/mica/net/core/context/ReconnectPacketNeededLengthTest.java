/*
 * Copyright (c) 2019-2029, Dreamlu 卢春梦 (596392912@qq.com & dreamlu.net).
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.dreamlu.mica.net.core.context;

import net.dreamlu.mica.net.client.ClientChannelContext;
import net.dreamlu.mica.net.client.ReconnConf;
import net.dreamlu.mica.net.client.TioClient;
import net.dreamlu.mica.net.client.TioClientConfig;
import net.dreamlu.mica.net.client.intf.TioClientHandler;
import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.core.Node;
import net.dreamlu.mica.net.core.Tio;
import net.dreamlu.mica.net.core.TioConfig;
import net.dreamlu.mica.net.core.intf.EncodedPacket;
import net.dreamlu.mica.net.core.intf.Packet;
import net.dreamlu.mica.net.server.TioServer;
import net.dreamlu.mica.net.server.TioServerConfig;
import net.dreamlu.mica.net.server.intf.TioServerHandler;
import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 断线重连后帧长门槛残留的回归测试。
 * <p>
 * 背景：应用解包时会告诉框架「这一帧还差多少字节」（{@code packetNeededLength}），
 * 断流时这个值会残留在连接上下文上。重连复用同一个连接上下文，
 * 于是旧连接的帧长门槛被带到新连接上——新连接发来的短帧因为「不够旧门槛长度」
 * 被判成半包，必须等后续更多数据才解包，首条消息被压住。
 * </p>
 * <p>
 * 端到端场景：服务端先发一个声明了长正文、但只发了头部的半包（客户端因此记下 1002 字节的门槛），
 * 随后连接断开；重连后服务端改发一个短帧，短帧必须立刻被解出来。
 * </p>
 */
class ReconnectPacketNeededLengthTest {
	/**
	 * 帧头长度：2 字节大端
	 */
	private static final int HEADER_LEN = 2;
	/**
	 * 断流前那一帧声明的正文长度（远大于重连后的短帧）
	 */
	private static final int LONG_BODY_LEN = 1000;
	/**
	 * 重连后那一帧的正文长度
	 */
	private static final int SHORT_BODY_LEN = 2;
	/**
	 * 客户端请求的长度（固定长度，便于服务端按请求推进场景）
	 */
	private static final int REQUEST_LEN = 4;
	/**
	 * 短帧的正文
	 */
	private static final String SHORT_BODY = "ok";
	/**
	 * 整体超时（毫秒）
	 */
	private static final long TIMEOUT_MS = 20_000L;

	/**
	 * 重连的入口必须清掉上一条连接留下的帧长门槛。
	 * <p>
	 * 新连接的帧长与旧连接无关，沿用旧门槛会把新连接发来的短帧当成半包压住。
	 * </p>
	 */
	@Test
	void resetForReconnectShouldClearPacketNeededLength() {
		TioClientConfig config = new TioClientConfig(new NoopClientHandler(), null);
		ClientChannelContext context = new ClientChannelContext(config);
		context.setPacketNeededLength(HEADER_LEN + LONG_BODY_LEN);

		context.resetForReconnect();

		assertNull(context.packetNeededLength, "重连入口必须清掉旧连接留下的帧长门槛");
	}

	@Test
	void reconnectShouldClearStalePacketNeededLength() throws Exception {
		int port;
		try (ServerSocket socket = new ServerSocket(0)) {
			port = socket.getLocalPort();
		}

		// 服务端按「连接」计数，不是按「请求」计数：短帧只在新连接上发
		Map<ChannelContext, Integer> connIndexMap = new ConcurrentHashMap<>();
		AtomicInteger connSeq = new AtomicInteger();
		// 半包只发一次：保证断流时没有旧连接的数据还在路上，避免测试自身引入竞态
		AtomicBoolean partialSent = new AtomicBoolean(false);
		// 客户端收到半包（记下帧长门槛）
		CountDownLatch partialSeen = new CountDownLatch(1);
		// 客户端收到重连后的短帧
		CountDownLatch shortFrameReceived = new CountDownLatch(1);
		AtomicReference<String> clientPayload = new AtomicReference<>();

		TioServerHandler serverHandler = new TioServerHandler() {
			@Override
			public Packet decode(ByteBuffer buffer, int limit, int position, int readableLength, ChannelContext ctx) {
				if (readableLength < REQUEST_LEN) {
					// 半包，不消费缓冲区
					return null;
				}
				byte[] body = new byte[REQUEST_LEN];
				for (int i = 0; i < REQUEST_LEN; i++) {
					body[i] = buffer.get(position + i);
				}
				buffer.position(position + REQUEST_LEN);
				return new EncodedPacket(body);
			}

			@Override
			public ByteBuffer encode(Packet packet, TioConfig tioConfig, ChannelContext ctx) {
				return packet.getPreEncodedByteBuffer();
			}

			@Override
			public void handler(Packet packet, ChannelContext ctx) {
				Integer index = connIndexMap.get(ctx);
				if (index == null) {
					index = connSeq.incrementAndGet();
					connIndexMap.put(ctx, index);
				}
				if (index == 1) {
					// 第一条连接：发一个「声明长正文、只发头部」的半包
					if (partialSent.compareAndSet(false, true)) {
						Tio.send(ctx, new EncodedPacket(partialLongFrame()));
					}
					return;
				}
				// 重连后的新连接：发一个短帧
				Tio.send(ctx, new EncodedPacket(shortFrame()));
			}
		};

		TioClientHandler clientHandler = new TioClientHandler() {
			@Override
			public Packet decode(ByteBuffer buffer, int limit, int position, int readableLength, ChannelContext ctx) {
				if (readableLength < HEADER_LEN) {
					ctx.setPacketNeededLength(HEADER_LEN);
					return null;
				}
				int bodyLen = ((buffer.get(position) & 0xFF) << 8) | (buffer.get(position + 1) & 0xFF);
				int need = HEADER_LEN + bodyLen;
				if (readableLength < need) {
					// 半包：告诉框架这一帧还差多少字节
					ctx.setPacketNeededLength(need);
					if (bodyLen == LONG_BODY_LEN) {
						partialSeen.countDown();
					}
					return null;
				}
				byte[] body = new byte[bodyLen];
				for (int i = 0; i < bodyLen; i++) {
					body[i] = buffer.get(position + HEADER_LEN + i);
				}
				buffer.position(position + need);
				return new EncodedPacket(body);
			}

			@Override
			public ByteBuffer encode(Packet packet, TioConfig tioConfig, ChannelContext ctx) {
				return packet.getPreEncodedByteBuffer();
			}

			@Override
			public void handler(Packet packet, ChannelContext ctx) {
				clientPayload.set(new String(((EncodedPacket) packet).getBytes(), StandardCharsets.UTF_8));
				shortFrameReceived.countDown();
			}

			@Override
			public Packet heartbeatPacket(ChannelContext context) {
				return null;
			}
		};

		TioServerConfig serverConfig = new TioServerConfig("reconnect-needed-length-server", serverHandler, null);
		TioServer server = new TioServer(port, serverConfig);
		server.start();

		TioClientConfig clientConfig = new TioClientConfig(clientHandler, null);
		// 关掉默认心跳，避免定时任务干扰
		clientConfig.setHeartbeatTimeout(0);
		// 关掉慢包攻击检测：它会在连续解码失败后清掉帧长门槛并断链，
		// 那条自愈路径会把本用例要验证的缺陷掩盖掉
		clientConfig.enableSlowPacketDetection = false;
		// 断流后自动重连
		clientConfig.setReconnConf(new ReconnConf(200L, -1));
		TioClient client = new TioClient(clientConfig);

		AtomicReference<ClientChannelContext> ctxRef = new AtomicReference<>();
		Thread sender = new Thread(() -> {
			while (shortFrameReceived.getCount() > 0) {
				try {
					ClientChannelContext ctx = ctxRef.get();
					if (ctx != null) {
						Tio.send(ctx, new EncodedPacket("ping".getBytes(StandardCharsets.UTF_8)));
					}
				} catch (Throwable e) {
					// 断线重连期间发送失败是正常的
				}
				try {
					Thread.sleep(100L);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return;
				}
			}
		});
		sender.setDaemon(true);

		try {
			ClientChannelContext context = client.connect(new Node("127.0.0.1", port), 5000);
			assertNotNull(context, "客户端应连接成功");
			ctxRef.set(context);
			sender.start();

			// 等客户端收到半包，此时它记下了 1002 字节的帧长门槛
			assertTrue(partialSeen.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "客户端未收到服务端发的半包");
			assertNotNull(context.packetNeededLength, "客户端应记下这一帧还需要的字节数");
			assertEquals(HEADER_LEN + LONG_BODY_LEN, context.packetNeededLength.intValue(),
				"客户端应记下这一帧还需要的字节数");

			// 断流：走正常的关闭流程
			Tio.close(context, "测试断流");

			// 重连后服务端发的是短帧，必须立刻被解出来
			assertTrue(shortFrameReceived.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
				"重连后的短帧没有立即被解出来（旧的帧长门槛残留压住了首包）");
			assertEquals(SHORT_BODY, clientPayload.get());
		} finally {
			client.stop();
			server.stop();
		}
	}

	/**
	 * 构造「声明了长正文、但只发了头部」的半包
	 *
	 * @return 半包的字节
	 */
	private static byte[] partialLongFrame() {
		byte[] bytes = new byte[HEADER_LEN + 10];
		bytes[0] = (byte) ((LONG_BODY_LEN >> 8) & 0xFF);
		bytes[1] = (byte) (LONG_BODY_LEN & 0xFF);
		return bytes;
	}

	/**
	 * 构造重连后服务端发的短帧
	 *
	 * @return 短帧的字节
	 */
	private static byte[] shortFrame() {
		byte[] body = SHORT_BODY.getBytes(StandardCharsets.UTF_8);
		byte[] bytes = new byte[HEADER_LEN + body.length];
		bytes[0] = (byte) ((SHORT_BODY_LEN >> 8) & 0xFF);
		bytes[1] = (byte) (SHORT_BODY_LEN & 0xFF);
		System.arraycopy(body, 0, bytes, HEADER_LEN, body.length);
		return bytes;
	}

	/**
	 * 只用来占位的处理器，单元级用例不建立连接
	 */
	private static final class NoopClientHandler implements TioClientHandler {
		@Override
		public Packet decode(ByteBuffer buffer, int limit, int position, int readableLength, ChannelContext context) {
			return null;
		}

		@Override
		public ByteBuffer encode(Packet packet, TioConfig tioConfig, ChannelContext context) {
			return packet.getPreEncodedByteBuffer();
		}

		@Override
		public void handler(Packet packet, ChannelContext context) {
		}

		@Override
		public Packet heartbeatPacket(ChannelContext context) {
			return null;
		}
	}
}
