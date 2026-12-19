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

package net.dreamlu.mica.net.core.client;

import net.dreamlu.mica.net.client.ClientChannelContext;
import net.dreamlu.mica.net.client.TioClient;
import net.dreamlu.mica.net.client.TioClientConfig;
import net.dreamlu.mica.net.client.intf.TioClientHandler;
import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.core.Node;
import net.dreamlu.mica.net.core.TioConfig;
import net.dreamlu.mica.net.core.intf.Packet;
import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TioClient#stop()} 的回归测试。
 * <p>
 * 背景：stop 原本只停了时间轮与两个线程池，既没关 channelGroup，也没遍历已连接通道逐个关闭，
 * 返回成功后活动 TCP 通道仍然开着（fd 泄漏、连接残留）。
 * 服务端的同名方法一直有关闭动作，客户端应对齐。
 * </p>
 */
class TioClientStopTest {

	@Test
	void stopShouldCloseActiveChannels() throws Exception {
		ServerSocket serverSocket = new ServerSocket(0);
		AtomicReference<Socket> peerRef = new AtomicReference<>();
		// 服务端只负责 accept：连接建立后不读写
		Thread acceptor = new Thread(() -> {
			try {
				peerRef.set(serverSocket.accept());
			} catch (Exception e) {
				// 服务端 socket 被关闭时结束
			}
		});
		acceptor.setDaemon(true);
		acceptor.start();

		try {
			TioClientConfig config = new TioClientConfig(new NoopHandler(), null);
			// 关掉默认心跳，避免定时任务干扰
			config.setHeartbeatTimeout(0);
			TioClient client = new TioClient(config);
			try {
				ClientChannelContext context = client.connect(new Node("127.0.0.1", serverSocket.getLocalPort()), 5000);
				assertNotNull(context, "客户端应连接成功");
				assertTrue(config.connecteds.contains(context), "已连接的通道应登记在 connecteds 中");
				assertTrue(context.asynchronousSocketChannel.isOpen(), "连接建立后 socket 应是打开的");

				client.stop();

				// stop 返回后，活动通道必须全部关闭
				assertFalse(context.asynchronousSocketChannel.isOpen(), "stop 之后活动通道的 socket 必须关闭");
				assertTrue(context.isClosed(), "stop 之后活动通道必须处于已关闭状态");
				assertTrue(config.connecteds.isEmpty(), "stop 之后不应再有已连接的活动通道");
				assertTrue(config.connections.isEmpty(), "stop 之后不应再有残留的连接");
			} finally {
				// 重复 stop 不应抛异常
				client.stop();
			}
		} finally {
			Socket peer = peerRef.get();
			if (peer != null) {
				try {
					peer.close();
				} catch (Exception e) {
					// 忽略
				}
			}
			serverSocket.close();
		}
	}

	@Test
	void stopShouldBeIdempotent() throws Exception {
		TioClientConfig config = new TioClientConfig(new NoopHandler(), null);
		config.setHeartbeatTimeout(0);
		TioClient client = new TioClient(config);
		try {
			client.stop();
			// 重复 stop：返回同样的结果，不抛异常
			client.stop();
		} catch (Exception e) {
			throw new AssertionError("重复 stop 不应抛异常", e);
		}
	}

	/**
	 * 只用来占位的处理器，本用例不收发业务数据
	 */
	private static final class NoopHandler implements TioClientHandler {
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
