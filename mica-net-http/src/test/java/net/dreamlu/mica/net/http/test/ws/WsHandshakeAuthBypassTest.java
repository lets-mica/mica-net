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

package net.dreamlu.mica.net.http.test.ws;

import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.http.common.HttpResponse;
import net.dreamlu.mica.net.websocket.common.WsRequest;
import net.dreamlu.mica.net.websocket.server.WsServerStarter;
import net.dreamlu.mica.net.websocket.server.handler.IWsMsgHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * WebSocket 握手鉴权绕过回归测试。
 * <p>
 * 攻击手法：把合法的 HTTP Upgrade 请求与一条 Masked TEXT 帧管线化在
 * <b>同一个 TCP 报文</b>里发给服务端。服务端一次 read 就会拿到两部分数据，
 * 解码循环会先解出握手请求，紧接着解出后面的帧。
 * <p>
 * 之前的实现里，协议层校验通过（拿到 101）就置了「已握手」标志，
 * 而真正的身份/权限校验在业务层 {@code IWsMsgHandler#handshake} 里才执行，
 * 于是业务层拒绝握手之前，后续帧已经被派发到 {@code onText}，
 * 鉴权被完全绕过。
 *
 * @author DreamLu
 */
class WsHandshakeAuthBypassTest {

	private WsServerStarter starter;
	/**
	 * 服务端监听端口
	 */
	private int port;

	@AfterEach
	void tearDown() {
		if (starter != null) {
			starter.stop();
			starter = null;
		}
	}

	/**
	 * 业务层拒绝握手（返回 401）时，管线化发送的帧不能到达 onText。
	 */
	@Test
	void pipelinedFrameAfterRejectedHandshake_shouldNotReachOnText() throws Exception {
		AtomicInteger onTextCount = new AtomicInteger();
		startServer(new IWsMsgHandler() {
			@Override
			public HttpResponse handshake(net.dreamlu.mica.net.http.common.HttpRequest request, HttpResponse response, ChannelContext context) {
				// 业务层拒绝：返回 401
				HttpResponse resp = new HttpResponse();
				resp.setStatus(net.dreamlu.mica.net.http.common.HttpResponseStatus.C401);
				return resp;
			}

			@Override
			public Object onText(WsRequest request, String text, ChannelContext context) {
				onTextCount.incrementAndGet();
				return "echo:" + text;
			}
		});

		int port = this.port;
		try (Socket socket = new Socket("127.0.0.1", port)) {
			socket.setSoTimeout(3000);
			OutputStream out = socket.getOutputStream();

			// 握手请求与 Masked TEXT 帧一次性发出
			byte[] handshake = ("GET /ws HTTP/1.1\r\n"
					+ "Host: 127.0.0.1\r\n"
					+ "Upgrade: websocket\r\n"
					+ "Connection: Upgrade\r\n"
					+ "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
					+ "Sec-WebSocket-Version: 13\r\n"
					+ "\r\n").getBytes(StandardCharsets.US_ASCII);
			byte[] frame = maskedTextFrame("BYPASS");

			out.write(handshake);
			out.write(frame);
			out.flush();

			// 等服务端处理完并关闭连接
			InputStream in = socket.getInputStream();
			byte[] buf = new byte[1024];
			try {
				while (in.read(buf) > 0) {
					// 读到 EOF 为止
				}
			} catch (Exception ignored) {
				// 超时或连接被关闭都属正常
			}
		}

		Thread.sleep(300);
		assertEquals(0, onTextCount.get(), "握手被拒绝后，帧不应被派发给 onText");
	}

	/**
	 * 业务层直接返回 null 表示拒绝握手时，同样不能绕过。
	 */
	@Test
	void pipelinedFrameAfterNullHandshake_shouldNotReachOnText() throws Exception {
		AtomicInteger onTextCount = new AtomicInteger();
		startServer(new IWsMsgHandler() {
			@Override
			public HttpResponse handshake(net.dreamlu.mica.net.http.common.HttpRequest request, HttpResponse response, ChannelContext context) {
				// 业务层拒绝：返回 null
				return null;
			}

			@Override
			public Object onText(WsRequest request, String text, ChannelContext context) {
				onTextCount.incrementAndGet();
				return "echo:" + text;
			}
		});

		int port = this.port;
		try (Socket socket = new Socket("127.0.0.1", port)) {
			socket.setSoTimeout(3000);
			OutputStream out = socket.getOutputStream();

			byte[] handshake = ("GET /ws HTTP/1.1\r\n"
					+ "Host: 127.0.0.1\r\n"
					+ "Upgrade: websocket\r\n"
					+ "Connection: Upgrade\r\n"
					+ "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
					+ "Sec-WebSocket-Version: 13\r\n"
					+ "\r\n").getBytes(StandardCharsets.US_ASCII);
			out.write(handshake);
			out.write(maskedTextFrame("BYPASS"));
			out.flush();

			InputStream in = socket.getInputStream();
			byte[] buf = new byte[1024];
			try {
				while (in.read(buf) > 0) {
					// 读到 EOF 为止
				}
			} catch (Exception ignored) {
				// 超时或连接被关闭都属正常
			}
		}

		Thread.sleep(300);
		assertEquals(0, onTextCount.get(), "握手被拒绝后，帧不应被派发给 onText");
	}

	/**
	 * 正常放行时，握手之后发送的帧必须能正常到达 onText（确认没把正常路径改坏）。
	 */
	@Test
	void frameAfterAcceptedHandshake_shouldReachOnText() throws Exception {
		AtomicInteger onTextCount = new AtomicInteger();
		startServer(new IWsMsgHandler() {
			@Override
			public Object onText(WsRequest request, String text, ChannelContext context) {
				onTextCount.incrementAndGet();
				return "echo:" + text;
			}
		});

		int port = this.port;
		try (Socket socket = new Socket("127.0.0.1", port)) {
			socket.setSoTimeout(3000);
			OutputStream out = socket.getOutputStream();

			byte[] handshake = ("GET /ws HTTP/1.1\r\n"
					+ "Host: 127.0.0.1\r\n"
					+ "Upgrade: websocket\r\n"
					+ "Connection: Upgrade\r\n"
					+ "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
					+ "Sec-WebSocket-Version: 13\r\n"
					+ "\r\n").getBytes(StandardCharsets.US_ASCII);
			out.write(handshake);
			out.flush();

			// 先读完 101 响应，确保业务层已经放行
			InputStream in = socket.getInputStream();
			byte[] buf = new byte[1024];
			int read = in.read(buf);
			String response = new String(buf, 0, Math.max(read, 0), StandardCharsets.US_ASCII);
			org.junit.jupiter.api.Assertions.assertTrue(response.startsWith("HTTP/1.1 101"),
					"握手应返回 101，实际: " + response);

			// 再发一个正常的帧
			out.write(maskedTextFrame("hello"));
			out.flush();

			Thread.sleep(300);
		}

		assertEquals(1, onTextCount.get(), "放行后的帧必须能到达 onText");
	}

	/**
	 * 构造一条客户端侧的 Masked TEXT 帧（RFC 6455 §5.3）。
	 */
	private static byte[] maskedTextFrame(String text) {
		byte[] payload = text.getBytes(StandardCharsets.UTF_8);
		// 客户端必须掩码，掩码值用固定字节即可
		byte[] mask = {0x12, 0x34, 0x56, 0x78};
		byte[] masked = new byte[payload.length];
		for (int i = 0; i < payload.length; i++) {
			masked[i] = (byte) (payload[i] ^ mask[i % 4]);
		}
		byte[] frame = new byte[6 + payload.length];
		frame[0] = (byte) 0x81;
		// 0x80 表示掩码，长度用 7 位
		frame[1] = (byte) (0x80 | payload.length);
		System.arraycopy(mask, 0, frame, 2, 4);
		System.arraycopy(masked, 0, frame, 6, payload.length);
		return frame;
	}

	private void startServer(IWsMsgHandler handler) throws Exception {
		port = findFreePort();
		starter = new WsServerStarter(port, handler);
		starter.start();
	}

	private static int findFreePort() throws Exception {
		try (ServerSocket socket = new ServerSocket(0)) {
			return socket.getLocalPort();
		}
	}

}
