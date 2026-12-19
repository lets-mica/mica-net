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

package net.dreamlu.mica.net.core.stat;

import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.core.TioConfig;
import net.dreamlu.mica.net.core.WriteCompletionHandler.WriteCompletionVo;
import net.dreamlu.mica.net.core.intf.Packet;
import net.dreamlu.mica.net.server.ServerChannelContext;
import net.dreamlu.mica.net.server.TioServerConfig;
import net.dreamlu.mica.net.server.intf.TioServerHandler;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousSocketChannel;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 写完成统计的回归测试。
 * <p>
 * 背景：一次发送可能被拆成多段（scatter-write 续写），每个写完成回调只带本段字节数。
 * 统计原先只用最后一段的字节数，导致 sentBytes 明显小于真实发出的字节数。
 * 统计必须覆盖本次发送的全部字节。
 * </p>
 */
class WriteCompletionHandlerStatTest {

	@Test
	void segmentedWriteShouldCountAllWrittenBytes() throws Exception {
		ServerSocket serverSocket = new ServerSocket(0);
		AtomicReference<Socket> peerRef = new AtomicReference<>();
		AsynchronousSocketChannel socket = AsynchronousSocketChannel.open();
		try {
			socket.connect(new InetSocketAddress("127.0.0.1", serverSocket.getLocalPort())).get();
			// 对端把数据读走，避免写阻塞
			Socket peer = serverSocket.accept();
			peerRef.set(peer);

			TioServerConfig config = new TioServerConfig(new NoopServerHandler(), null);
			ServerChannelContext channelContext = new ServerChannelContext(config, "write-stat-test");
			channelContext.setAsynchronousSocketChannel(socket);

			// 两段共 16 字节
			ByteBuffer first = ByteBuffer.wrap(new byte[8]);
			ByteBuffer second = ByteBuffer.wrap(new byte[8]);
			// 模拟第一段写完：第一个 buffer 已写空，第二个还没写
			first.position(first.limit());

			WriteCompletionVo vo = new WriteCompletionVo(new ByteBuffer[]{first, second}, new Packet());
			// 第一段的写完成回调
			channelContext.writeCompletionHandler.completed(8L, vo);

			// 续写由真实 socket 完成，等统计落定
			long deadline = System.currentTimeMillis() + 5000L;
			while (channelContext.stat.sentBytes.get() < 16L && System.currentTimeMillis() < deadline) {
				Thread.sleep(10L);
			}

			assertEquals(16L, channelContext.stat.sentBytes.get(), "分段写的统计值应等于本次发送的总字节数");
			assertEquals(16L, config.groupStat.sentBytes.sum(), "分组统计同样应是本次发送的总字节数");
		} finally {
			socket.close();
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

	/**
	 * 只用来占位的处理器，本用例不走业务解码
	 */
	private static final class NoopServerHandler implements TioServerHandler {
		@Override
		public Packet decode(ByteBuffer buffer, int limit, int position, int readableLength, ChannelContext ctx) {
			return null;
		}

		@Override
		public ByteBuffer encode(Packet packet, TioConfig tioConfig, ChannelContext ctx) {
			return packet.getPreEncodedByteBuffer();
		}

		@Override
		public void handler(Packet packet, ChannelContext ctx) {
		}
	}
}
