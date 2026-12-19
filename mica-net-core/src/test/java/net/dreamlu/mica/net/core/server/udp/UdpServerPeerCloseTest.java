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

package net.dreamlu.mica.net.core.server.udp;

import net.dreamlu.mica.net.core.intf.EncodedPacket;
import net.dreamlu.mica.net.core.intf.Packet;
import net.dreamlu.mica.net.core.intf.UdpChannel;
import net.dreamlu.mica.net.core.intf.UdpHandler;
import net.dreamlu.mica.net.core.udp.UdpConfig;
import net.dreamlu.mica.net.server.udp.UdpServer;
import net.dreamlu.mica.net.server.udp.UdpServerConfig;
import org.junit.jupiter.api.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UDP 对端会话关闭的回归测试。
 * <p>
 * 背景：空闲淘汰只是把会话从表里摘掉，旧会话对象还在业务手里，稍后才会真正 close。
 * 旧会话的关闭回调原先是「按地址无条件删除」，会把同一地址上已经换新的会话一起删掉，
 * 该地址后续的数据就找不到会话承接了。关闭回调必须只移除它自己。
 * </p>
 */
class UdpServerPeerCloseTest {

	@Test
	void closedOldPeerShouldNotRemoveNewPeerOfSameAddress() throws Exception {
		// 随机可用端口，避免与本机其它服务冲突
		int port;
		try (DatagramSocket socket = new DatagramSocket(0)) {
			port = socket.getLocalPort();
		}
		UdpServerConfig config = UdpServerConfig.builder()
			.port(port)
			// 空闲淘汰要快，才能造出「旧会话被摘出表、新会话顶上」的场景
			.peerIdleTimeoutMs(1L)
			.workerThreads(2)
			.maxPeers(16)
			.build();
		RecordingHandler handler = new RecordingHandler();
		UdpServer server = new UdpServer(config, handler);
		server.start();

		try (DatagramSocket client = new DatagramSocket()) {
			InetSocketAddress serverAddress = new InetSocketAddress("127.0.0.1", config.getPort());

			// 第一个包：建立旧会话
			send(client, serverAddress);
			assertTrue(awaitPackets(handler, 1), "服务端未收到第一个包");
			UdpChannel oldPeer = handler.channels.get(0);

			// 等空闲淘汰把旧会话摘出表（旧会话对象仍在业务手里）
			assertTrue(awaitPeerCount(server, 0), "旧会话没有被空闲淘汰摘出");

			// 第二个包：同一地址新建会话
			send(client, serverAddress);
			assertTrue(awaitPackets(handler, 2), "服务端未收到第二个包");
			UdpChannel newPeer = handler.channels.get(1);
			assertNotSame(oldPeer, newPeer, "同地址的新会话应是另一个对象");

			// 旧会话此时才真正关闭：不能把同地址的新会话一起删掉
			oldPeer.close("旧会话关闭");
			assertEquals(1, server.getPeerChannelCount(), "旧会话关闭不应删掉同地址的新会话");

			// 第三个包：仍应由新会话承接
			send(client, serverAddress);
			assertTrue(awaitPackets(handler, 3), "服务端未收到第三个包");
			assertEquals(newPeer, handler.channels.get(2), "同地址的后续数据应继续由新会话承接");
		} finally {
			server.close();
		}
	}

	/**
	 * 发送一个测试报文
	 *
	 * @param client        客户端 socket
	 * @param serverAddress 服务端地址
	 */
	private static void send(DatagramSocket client, InetSocketAddress serverAddress) throws Exception {
		byte[] payload = "ping".getBytes("UTF-8");
		client.send(new DatagramPacket(payload, payload.length, serverAddress));
	}

	/**
	 * 等待服务端处理到指定数量的报文
	 *
	 * @param handler 处理器
	 * @param count   期望数量
	 * @return true 表示在等待期内达到期望数量
	 */
	private static boolean awaitPackets(RecordingHandler handler, int count) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 10_000L;
		while (handler.channels.size() < count && System.currentTimeMillis() < deadline) {
			Thread.sleep(10L);
		}
		return handler.channels.size() >= count;
	}

	/**
	 * 等待服务端的会话数达到指定值
	 *
	 * @param server 服务端
	 * @param count  期望数量
	 * @return true 表示在等待期内达到期望数量
	 */
	private static boolean awaitPeerCount(UdpServer server, int count) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 10_000L;
		while (server.getPeerChannelCount() != count && System.currentTimeMillis() < deadline) {
			Thread.sleep(10L);
		}
		return server.getPeerChannelCount() == count;
	}

	/**
	 * 记录每个报文对应的会话
	 */
	private static final class RecordingHandler implements UdpHandler {
		private final List<UdpChannel> channels = new CopyOnWriteArrayList<>();

		@Override
		public Packet decode(ByteBuffer buffer, int limit, int position, int readableLength, UdpChannel channel) {
			byte[] body = new byte[readableLength];
			for (int i = 0; i < readableLength; i++) {
				body[i] = buffer.get(position + i);
			}
			// 一个 datagram 当成一个完整包
			buffer.position(limit);
			return new EncodedPacket(body);
		}

		@Override
		public ByteBuffer encode(Packet packet, UdpConfig config, UdpChannel channel) {
			return packet.getPreEncodedByteBuffer();
		}

		@Override
		public void handler(Packet packet, UdpChannel channel) {
			channels.add(channel);
		}
	}
}
