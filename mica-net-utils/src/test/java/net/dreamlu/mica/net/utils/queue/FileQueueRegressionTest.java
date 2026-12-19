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

package net.dreamlu.mica.net.utils.queue;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * FileQueue 回归测试
 * <p>
 * 覆盖两个缺陷：
 * 1. 队列关闭后，同路径重新构建会拿到已关闭的旧实例，写入被静默丢弃（ROB-06-3）
 * 2. byte[] 写入口没有长度校验，能写入读端读不出来的记录（ROB-04）
 *
 * @author L.cm
 */
public class FileQueueRegressionTest {
	/**
	 * 映射文件尺寸，测试用小值，避免产生几百 MB 的文件
	 */
	private static final long MAX_FILE_SIZE = 1024 * 1024L;
	/**
	 * 单条数据的最大长度
	 */
	private static final int MAX_DATA_SIZE = 64;

	/**
	 * 队列关闭后，同路径重新构建必须拿到新实例，且写入不能丢
	 */
	@Test
	public void close_thenRebuildSamePath_shouldNotLoseWrite() throws IOException {
		Path path = Files.createTempDirectory("file-queue-rebuild");
		try {
			FileQueue<String> first = build(path);
			first.put("first", FileQueueRegressionTest::toBytes);
			assertEquals("first", first.poll(FileQueueRegressionTest::toText));

			first.close();

			// 关闭后同路径重新构建：必须拿到新实例，否则写入会被静默丢弃
			FileQueue<String> second = build(path);
			assertNotSame(first, second);

			second.put("second", FileQueueRegressionTest::toBytes);
			assertEquals("second", second.poll(FileQueueRegressionTest::toText));
			second.close();
		} finally {
			deleteRecursively(path);
		}
	}

	/**
	 * 未关闭时，同路径重复构建仍然复用缓存中的实例
	 */
	@Test
	public void build_samePathTwice_shouldReturnSameInstance() throws IOException {
		Path path = Files.createTempDirectory("file-queue-cache");
		try {
			FileQueue<String> first = build(path);
			FileQueue<String> second = build(path);
			assertSame(first, second);

			first.put("hello", FileQueueRegressionTest::toBytes);
			// 两个实例共用同一个队列，数据能互相读到
			assertEquals("hello", second.poll(FileQueueRegressionTest::toText));
			first.close();
		} finally {
			deleteRecursively(path);
		}
	}

	/**
	 * byte[] 写入口超长时必须抛异常，且不能把数据写进队列
	 */
	@Test
	public void put_byteArrayExceedsMaxDataSize_shouldThrowAndKeepExistingData() throws IOException {
		Path path = Files.createTempDirectory("file-queue-length");
		try {
			FileQueue<byte[]> queue = build(path);
			byte[] exist = "exist".getBytes(StandardCharsets.UTF_8);
			queue.put(exist);

			byte[] tooLong = new byte[MAX_DATA_SIZE + 1];
			IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> queue.put(tooLong));
			assertTrue(e.getMessage().contains(String.valueOf(MAX_DATA_SIZE)),
				"异常信息应包含最大长度, 实际: " + e.getMessage());
			assertTrue(e.getMessage().contains(String.valueOf(MAX_DATA_SIZE + 1)),
				"异常信息应包含实际长度, 实际: " + e.getMessage());

			// 超长数据没有写入，队列中已有数据不受影响
			assertArrayEquals(exist, queue.poll(bytes -> bytes));
			assertNull(queue.poll(bytes -> bytes));
			queue.close();
		} finally {
			deleteRecursively(path);
		}
	}

	/**
	 * 读到长度非法的记录时，队列必须被作废并抛出明确异常，
	 * 不能停在「抛错但游标不动」这种会反复读到同一条坏记录的状态
	 */
	@Test
	public void poll_invalidRecordLength_shouldInvalidateQueue() throws IOException {
		Path path = Files.createTempDirectory("file-queue-corrupt");
		try {
			FileQueue<byte[]> queue = build(path);
			queue.put("normal".getBytes(StandardCharsets.UTF_8));
			// 模拟旧版本写入的超长记录，绕过写入侧的长度校验
			writeOversizedRecord(queue, MAX_DATA_SIZE + 10);

			// 正常记录照常读出
			assertArrayEquals("normal".getBytes(StandardCharsets.UTF_8), queue.poll(bytes -> bytes));

			// 读到超长记录时抛异常并作废队列
			IllegalStateException e = assertThrows(IllegalStateException.class, () -> queue.poll(bytes -> bytes));
			assertTrue(e.getMessage().contains("损坏"), "异常信息应说明队列已损坏, 实际: " + e.getMessage());

			// 队列已作废：后续读取继续抛异常，不会静默返回 null，也不会反复读到同一条坏记录
			assertThrows(IllegalStateException.class, () -> queue.poll(bytes -> bytes));
			// 整个队列作废：写入同样不再接受，避免脏数据继续堆积
			assertThrows(IllegalStateException.class, () -> queue.put(new byte[4]));
			queue.close();
		} finally {
			deleteRecursively(path);
		}
	}

	/**
	 * 队列关闭后写入必须抛异常，不能静默丢数据
	 */
	@Test
	public void put_afterClose_shouldThrowIllegalStateException() throws IOException {
		Path path = Files.createTempDirectory("file-queue-put-closed");
		try {
			FileQueue<byte[]> queue = build(path);
			queue.close();

			IllegalStateException e = assertThrows(IllegalStateException.class,
				() -> queue.put("hello".getBytes(StandardCharsets.UTF_8)));
			assertTrue(e.getMessage().contains("已关闭"), "异常信息应说明队列已关闭, 实际: " + e.getMessage());
		} finally {
			deleteRecursively(path);
		}
	}

	/**
	 * 队列关闭后读取必须抛异常，不能静默返回 null 让调用方误判成「没有数据」
	 */
	@Test
	public void poll_afterClose_shouldThrowIllegalStateException() throws IOException {
		Path path = Files.createTempDirectory("file-queue-poll-closed");
		try {
			FileQueue<byte[]> queue = build(path);
			queue.close();

			IllegalStateException e = assertThrows(IllegalStateException.class, () -> queue.poll(bytes -> bytes));
			assertTrue(e.getMessage().contains("已关闭"), "异常信息应说明队列已关闭, 实际: " + e.getMessage());
		} finally {
			deleteRecursively(path);
		}
	}

	private static <E> FileQueue<E> build(Path path) {
		return FileQueue.builder()
			.path(path)
			.maxFileSize(MAX_FILE_SIZE)
			.maxDataSize(MAX_DATA_SIZE)
			.build();
	}

	private static String toText(byte[] bytes) {
		return new String(bytes, StandardCharsets.UTF_8);
	}

	private static byte[] toBytes(String text) {
		return text.getBytes(StandardCharsets.UTF_8);
	}

	/**
	 * 模拟旧版本写入的超长记录：直接调用 Writer 的内部写入方法，绕过写入侧的长度校验。
	 * 写入侧已经拦截超长数据，这里只能通过反射构造脏数据来验证读端的处理逻辑。
	 */
	private static void writeOversizedRecord(FileQueue<?> queue, int size) {
		try {
			Field writerField = FileQueue.class.getDeclaredField("writer");
			writerField.setAccessible(true);
			Writer<?> writer = (Writer<?>) writerField.get(queue);

			Method writeData = Writer.class.getDeclaredMethod("writeData", byte[].class);
			writeData.setAccessible(true);
			writeData.invoke(writer, new Object[]{new byte[size]});
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("构造超长记录失败", e);
		}
	}

	private static void deleteRecursively(Path dir) {
		if (dir == null || !Files.exists(dir)) {
			return;
		}
		try (Stream<Path> paths = Files.walk(dir)) {
			paths.sorted(Comparator.reverseOrder()).forEach(p -> {
				try {
					Files.deleteIfExists(p);
				} catch (IOException e) {
					// 测试清理，删除失败不影响用例结果
				}
			});
		} catch (IOException e) {
			// 测试清理，忽略
		}
	}
}
