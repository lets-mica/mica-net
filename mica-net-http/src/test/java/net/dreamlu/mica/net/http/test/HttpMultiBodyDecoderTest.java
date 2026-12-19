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

package net.dreamlu.mica.net.http.test;

import net.dreamlu.mica.net.core.exception.TioDecodeException;
import net.dreamlu.mica.net.http.common.HttpConfig;
import net.dreamlu.mica.net.http.common.HttpMultiBodyDecoder;
import net.dreamlu.mica.net.http.common.HttpRequest;
import net.dreamlu.mica.net.http.common.UploadFile;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * multipart/form-data 解码测试。
 * <p>
 * 覆盖两类历史缺陷：
 * <ul>
 *   <li>解析 body 时缩窄了 buffer 的 limit 却没恢复，随后把 position 移到 limit 之后，
 *       必然抛 {@code IllegalArgumentException}，导致所有 multipart 上传 100% 失败；</li>
 *   <li>part 头部被截断（没有以空行结束）时，读取 header 的循环不会退出，
 *       不断往列表里追加数据，内存无限增长直到 OOM。</li>
 * </ul>
 *
 * @author DreamLu
 */
class HttpMultiBodyDecoderTest {

	private static final String BOUNDARY = "----WebKitFormBoundaryTest";

	/**
	 * 普通文本表单字段必须能正常解析。
	 */
	@Test
	void decodeTextField_shouldSucceed() throws Exception {
		HttpRequest request = new HttpRequest();
		byte[] body = buildBody(
				"Content-Disposition: form-data; name=\"username\"",
				"",
				"tom");
		HttpMultiBodyDecoder.decode(request, null, body, BOUNDARY, null, new HttpConfig());

		Object value = request.getParam().get("username");
		assertEquals("tom", value);
	}

	/**
	 * 多个字段必须都能解析出来。
	 */
	@Test
	void decodeMultipleFields_shouldSucceed() throws Exception {
		HttpRequest request = new HttpRequest();
		byte[] body = buildBody(
				"Content-Disposition: form-data; name=\"username\"",
				"",
				"tom",
				"Content-Disposition: form-data; name=\"city\"",
				"",
				"changsha");
		HttpMultiBodyDecoder.decode(request, null, body, BOUNDARY, null, new HttpConfig());

		Object username = request.getParam().get("username");
		Object city = request.getParam().get("city");
		assertEquals("tom", username);
		assertEquals("changsha", city);
	}

	/**
	 * 文件字段的内容必须逐字节一致：
	 * 内容里含有 \0、\n、\r 以及非 UTF-8 字节，按字符集解码成 String 会破坏数据。
	 */
	@Test
	void decodeBinaryFile_shouldKeepBytesIntact() throws Exception {
		HttpRequest request = new HttpRequest();
		byte[] fileContent = new byte[]{0x00, 0x0A, 0x0D, (byte) 0xFF, (byte) 0xFE, 0x41, 0x00, 0x0A};
		byte[] body = buildFileBody("uploadFile", fileContent);
		HttpMultiBodyDecoder.decode(request, null, body, BOUNDARY, null, new HttpConfig());

		Object value = request.getParam().get("uploadFile");
		assertTrue(value instanceof UploadFile, "文件字段应解析为 UploadFile");
		UploadFile uploadFile = (UploadFile) value;
		assertArrayEquals(fileContent, uploadFile.getData(), "文件内容必须逐字节一致");
		assertEquals(fileContent.length, uploadFile.getSize());
	}

	/**
	 * 文件内容里包含恰好等于 boundary 的字节序列是不允许的（协议本身要求 boundary 唯一），
	 * 这里确认解析器不会把 body 里的换行误判为 boundary。
	 */
	@Test
	void decodeFileWithNewLines_shouldKeepBytesIntact() throws Exception {
		HttpRequest request = new HttpRequest();
		byte[] fileContent = "line1\r\nline2\nline3\r\n".getBytes(StandardCharsets.UTF_8);
		byte[] body = buildFileBody("uploadFile", fileContent);
		HttpMultiBodyDecoder.decode(request, null, body, BOUNDARY, null, new HttpConfig());

		UploadFile uploadFile = (UploadFile) request.getParam().get("uploadFile");
		assertArrayEquals(fileContent, uploadFile.getData());
	}

	/**
	 * 文件字段与文本字段混合时，两者都要正确解析（文件用字节查找 boundary 的新路径）。
	 */
	@Test
	void decodeMixedFileAndTextFields_shouldSucceed() throws Exception {
		HttpRequest request = new HttpRequest();
		byte[] fileContent = new byte[]{0x00, (byte) 0xFF, 0x0A, 0x41};
		byte[] head = ("--" + BOUNDARY + "\r\n"
				+ "Content-Disposition: form-data; name=\"file\"; filename=\"a.bin\"\r\n"
				+ "Content-Type: application/octet-stream\r\n"
				+ "\r\n").getBytes(StandardCharsets.UTF_8);
		byte[] middle = ("\r\n--" + BOUNDARY + "\r\n"
				+ "Content-Disposition: form-data; name=\"note\"\r\n"
				+ "\r\n"
				+ "hello\r\n").getBytes(StandardCharsets.UTF_8);
		byte[] tail = ("--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8);
		byte[] body = new byte[head.length + fileContent.length + middle.length + tail.length];
		System.arraycopy(head, 0, body, 0, head.length);
		System.arraycopy(fileContent, 0, body, head.length, fileContent.length);
		System.arraycopy(middle, 0, body, head.length + fileContent.length, middle.length);
		System.arraycopy(tail, 0, body, head.length + fileContent.length + middle.length, tail.length);

		HttpMultiBodyDecoder.decode(request, null, body, BOUNDARY, null, new HttpConfig());

		UploadFile file = (UploadFile) request.getParam().get("file");
		assertArrayEquals(fileContent, file.getData());
		assertEquals("hello", request.getParam().get("note"));
	}

	/**
	 * part 头部被截断（没有以空行结束）时必须抛异常退出，
	 * 不能无限循环把内存撑爆。
	 */
	@Test
	void decodeTruncatedHeader_shouldThrowInsteadOfLooping() throws Exception {
		HttpRequest request = new HttpRequest();
		// 只有 boundary 行和一个没有结尾的头部行，之后就是 EOF
		String body = "--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"a\"";
		byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);

		TioDecodeException ex = assertThrows(TioDecodeException.class,
				() -> HttpMultiBodyDecoder.decode(request, null, bodyBytes, BOUNDARY, null, new HttpConfig()));
		assertTrue(ex.getMessage() != null && ex.getMessage().contains("不完整"),
				"异常信息应说明头部不完整，实际: " + ex.getMessage());
	}

	/**
	 * body 被截断（找不到结束 boundary）时必须抛异常，不能静默丢数据。
	 */
	@Test
	void decodeTruncatedBody_shouldThrow() throws Exception {
		HttpRequest request = new HttpRequest();
		String body = "--" + BOUNDARY + "\r\n"
				+ "Content-Disposition: form-data; name=\"a\"\r\n"
				+ "\r\n"
				+ "value without end boundary";
		byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);

		assertThrows(TioDecodeException.class,
				() -> HttpMultiBodyDecoder.decode(request, null, bodyBytes, BOUNDARY, null, new HttpConfig()));
	}

	/**
	 * 空 body（只有结束 boundary）不应抛异常。
	 */
	@Test
	void decodeOnlyEndBoundary_shouldNotThrow() throws Exception {
		HttpRequest request = new HttpRequest();
		byte[] body = ("--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8);
		HttpMultiBodyDecoder.decode(request, null, body, BOUNDARY, null, new HttpConfig());
	}

	/**
	 * 构造 multipart 请求体：boundary + 若干字段 + 结束 boundary。
	 * <p>
	 * 每个 part 之间要用 boundary 行分隔：前一个 part 的 body 结束于下一个 boundary 行之前。
	 * </p>
	 *
	 * @param parts 每个 part 是「头部行、空行、内容」三段
	 */
	private static byte[] buildBody(String... parts) {
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < parts.length; i += 3) {
			sb.append("--").append(BOUNDARY).append("\r\n");
			sb.append(parts[i]).append("\r\n");
			sb.append("\r\n");
			sb.append(parts[i + 2]).append("\r\n");
		}
		sb.append("--").append(BOUNDARY).append("--\r\n");
		return sb.toString().getBytes(StandardCharsets.UTF_8);
	}

	/**
	 * 构造一个带文件字段的 multipart 请求体。
	 */
	private static byte[] buildFileBody(String fieldName, byte[] fileContent) {
		byte[] head = ("--" + BOUNDARY + "\r\n"
				+ "Content-Disposition: form-data; name=\"" + fieldName + "\"; filename=\"a.bin\"\r\n"
				+ "Content-Type: application/octet-stream\r\n"
				+ "\r\n").getBytes(StandardCharsets.UTF_8);
		byte[] tail = ("\r\n--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8);
		byte[] body = new byte[head.length + fileContent.length + tail.length];
		System.arraycopy(head, 0, body, 0, head.length);
		System.arraycopy(fileContent, 0, body, head.length, fileContent.length);
		System.arraycopy(tail, 0, body, head.length + fileContent.length, tail.length);
		return body;
	}

}
