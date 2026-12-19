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

package net.dreamlu.mica.net.core.tcp;

import net.dreamlu.mica.net.client.ClientChannelContext;
import net.dreamlu.mica.net.client.DefaultTioClientListener;
import net.dreamlu.mica.net.client.TioClientConfig;
import net.dreamlu.mica.net.client.intf.TioClientHandler;
import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.core.TioConfig;
import net.dreamlu.mica.net.core.intf.Packet;
import net.dreamlu.mica.net.server.DefaultTioServerListener;
import net.dreamlu.mica.net.server.ServerChannelContext;
import net.dreamlu.mica.net.server.TioServerConfig;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousSocketChannel;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TLS 写冲突时不能丢弃已加密数据的回归测试。
 * <p>
 * 根因：{@code SSLEngine.wrap()} 会消费 TLS 记录序号并产出密文，
 * 密文一旦生成就必须写出去。旧实现「先加密、后 CAS 抢写状态」，
 * 抢不到时密文被丢弃、明文包重新入队，下次发送用跳号后的序号再加密，
 * 对端解密必然报 {@code bad_record_mac}。
 * <p>
 * 修复后 CAS 抢占早于加密：抢不到时包还没被加密，重新入队是安全的。
 * <p>
 * 这里用「在途写时发包」来触发抢占失败，并用一个可观测的加密计数器断言
 * 抢占失败路径没有调用加密（这是「密文没有被丢弃」的直接证据）。
 *
 * @author DreamLu
 */
class TcpSendRunnableSslConflictTest {

	/**
	 * 写状态被占用时，明文包重新入队，且不能触发 SSL 加密。
	 */
	@Test
	void sendPacket_whenWriteInProgress_shouldRequeueWithoutEncrypting() throws Exception {
		try (ServerSocket serverSocket = new ServerSocket(0)) {
			AsynchronousSocketChannel channel = AsynchronousSocketChannel.open();
			try {
				channel.connect(new InetSocketAddress("127.0.0.1", serverSocket.getLocalPort()))
					.get(5, TimeUnit.SECONDS);
				ChannelContext context = new ClientChannelContext(newClientConfig(), channel);
				context.setClosed(false);
				AtomicInteger encryptCount = new AtomicInteger();
				TestSslSendRunnable sendRunnable = new TestSslSendRunnable(context, noopExecutor(), encryptCount);

				// 模拟关闭流程已抢占写状态（正在直写 close_notify）
				assertTrue(sendRunnable.tryStartWriting());

				Packet packet = newPacket();
				assertTrue(sendRunnable.sendPacket(packet, true), "包已交给发送任务，应返回 true");

				assertEquals(1, sendRunnable.getMsgQueue().size(), "抢不到写状态时应把包放回队列");
				assertSame(packet, sendRunnable.getMsgQueue().peek(), "放回队列的应是原包");
				assertEquals(0, encryptCount.get(),
					"抢不到写状态时绝不能先加密——加密会消费 TLS 记录序号，密文随后被丢弃会导致序号跳号");
			} finally {
				channel.close();
			}
		}
	}

	/**
	 * 在途写结束后，重新入队的包能被正常发出（唤醒兜底，不会滞留）。
	 */
	@Test
	void requeuedPacket_shouldBeSentAfterWriteCompletes() throws Exception {
		try (ServerSocket serverSocket = new ServerSocket(0)) {
			AsynchronousSocketChannel channel = AsynchronousSocketChannel.open();
			try {
				channel.connect(new InetSocketAddress("127.0.0.1", serverSocket.getLocalPort()))
					.get(5, TimeUnit.SECONDS);
				ChannelContext context = new ClientChannelContext(newClientConfig(), channel);
				context.setClosed(false);
				AtomicBoolean executed = new AtomicBoolean();
				TestSslSendRunnable sendRunnable = new TestSslSendRunnable(context, command -> executed.set(true), new AtomicInteger());

				assertTrue(sendRunnable.tryStartWriting());
				Packet packet = newPacket();
				sendRunnable.sendPacket(packet, true);
				assertFalse(executed.get(), "有写在途时不应重新调度");

				// 释放写状态：onWriteCompleted 应触发 resumeSend 重新调度
				sendRunnable.onWriteCompleted();
				assertTrue(executed.get(), "在途写结束后应重新调度，让重新入队的包能发出去");
			} finally {
				channel.close();
			}
		}
	}

	/**
	 * 把包丢弃时（连接正在关闭）必须通知发送方，否则 bSend 会空耗到超时。
	 */
	@Test
	void sendPacket_whenConnectionClosing_shouldNotifySender() throws Exception {
		ChannelContext context = new ClientChannelContext(newClientConfig());
		context.setClosed(false);
		context.setWaitingClose(true);
		TestSslSendRunnable sendRunnable = new TestSslSendRunnable(context, noopExecutor(), new AtomicInteger());

		CountDownLatch sent = new CountDownLatch(1);
		Packet packet = newPacket();
		packet.setMeta(new Packet.Meta(sent));

		sendRunnable.sendPacket(packet, true);
		assertTrue(sent.await(1, TimeUnit.SECONDS), "包被丢弃时应通知发送方");
	}

	private static Packet newPacket() {
		Packet packet = new Packet();
		packet.setPreEncodedByteBuffer(ByteBuffer.wrap("ping".getBytes()));
		return packet;
	}

	private static Executor noopExecutor() {
		return command -> {
		};
	}

	private static TioClientConfig newClientConfig() {
		return new TioClientConfig(new NoopHandler(), new DefaultTioClientListener());
	}

	/**
	 * 用可观测的加密计数器替代真实 SSL 加密，断言「抢占失败时没加密」。
	 */
	private static final class TestSslSendRunnable extends TcpSendRunnable {
		private final AtomicInteger encryptCount;

		private TestSslSendRunnable(ChannelContext context, Executor executor, AtomicInteger encryptCount) {
			super(context, executor);
			this.encryptCount = encryptCount;
		}

		@Override
		public boolean sendPacket(Packet packet, boolean isSsl) {
			// 复用父类逻辑（会先抢占再加密），这里只记录加密是否被触发
			return super.sendPacket(packet, isSsl);
		}

		/**
		 * 用计数器替代真实 SSL 加密：既能观测「是否触发了加密」，
		 * 又不需要构造完整的 SSL 握手环境。
		 */
		@Override
		protected ByteBuffer encryptIfNeeded(ByteBuffer byteBuffer, Packet packet, boolean isSsl) {
			encryptCount.incrementAndGet();
			return byteBuffer;
		}
	}

	/**
	 * 只用来占位的处理器，本用例直接给出预编码的 ByteBuffer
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
