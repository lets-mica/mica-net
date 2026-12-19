package net.dreamlu.mica.net.utils.queue;

import net.dreamlu.mica.net.utils.hutool.CollUtil;
import net.dreamlu.mica.net.utils.mica.ExceptionUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * 文件队列
 *
 * @param <E> 泛型
 * @author leon
 */
public final class FileQueue<E> {
	/**
	 * 队列缓存，同一个路径只保留一个实例。
	 * <p>
	 * 这里声明为 ConcurrentHashMap 而不是 Map，是为了能用 remove(key, value) 做原子的值比较移除，
	 * 关闭队列时只摘掉自己这一份，不会误删别人后来新建的实例。
	 */
	static final ConcurrentHashMap<Path, FileQueue<?>> CACHE = new ConcurrentHashMap<>(16);
	/**
	 * 关闭钩子全局只注册一次。
	 * <p>
	 * 原来的判断条件是 CACHE.size() == 1：同一个路径重复 build 时缓存没有变化，
	 * 会重复注册钩子；队列关闭后缓存被摘空再 build，也会重复注册。
	 */
	private static final AtomicBoolean SHUTDOWN_HOOK_REGISTERED = new AtomicBoolean(false);
	private static final Logger log = LoggerFactory.getLogger(FileQueue.class);
	private final Path path;
	private final Reader<E> reader;
	private final Writer<E> writer;

	FileQueue(Path path, long maxFileSize, long maxDataSize) throws IOException {
		this.path = path;
		if (Files.notExists(path)) {
			Files.createDirectories(path);
		}
		this.writer = new Writer<>(path, maxFileSize, maxDataSize);
		this.reader = new Reader<>(path, maxFileSize, maxDataSize, this.writer, this);
	}

	public static Builder builder() {
		return new Builder();
	}

	public void put(E element, Function<E, byte[]> mapper) {
		writer.write(element, mapper);
	}

	public void put(byte[] data) {
		writer.write(data);
	}

	public E take(Function<byte[], E> mapper) throws InterruptedException {
		return reader.take(mapper);
	}

	public E poll(Function<byte[], E> mapper) {
		return reader.poll(mapper);
	}

	public void close() throws IOException {
		try {
			writer.close();
		} finally {
			try {
				reader.close();
			} finally {
				// 必须把自己从缓存里摘掉：否则同一个路径再次 build 时，
				// computeIfAbsent 会拿回这个已关闭的旧实例，
				// 写入被静默丢弃（表现为「重开后所有写入凭空消失」）。
				CACHE.remove(path, this);
			}
		}
	}

	/**
	 * 读端发现数据损坏时作废整个队列：关闭资源并从缓存移除，
	 * 这样调用方可以用同样的路径重新构建队列，而不是一直拿到这个坏队列。
	 */
	void invalidate() {
		try {
			close();
		} catch (IOException e) {
			log.error("关闭损坏的文件队列异常, path:{}", path, e);
		}
	}

	public static final class Builder {
		private long maxFileSize = 100 * 1024 * 1024L; // 100m
		private long maxDataSize = 64 * 1024L; // 64k
		private Path path;

		public Builder path(String path) {
			this.path = Paths.get(path);
			return this;
		}

		public Builder path(Path path) {
			this.path = path;
			return this;
		}

		public Builder maxFileSize(long maxFileSize) {
			this.maxFileSize = maxFileSize;
			return this;
		}

		public Builder maxDataSize(long maxDataSize) {
			this.maxDataSize = maxDataSize;
			return this;
		}

		public <E> FileQueue<E> build() {
			FileQueue<?> queue = CollUtil.computeIfAbsent(CACHE, path, key -> {
				try {
					return new FileQueue<>(path, maxFileSize, maxDataSize);
				} catch (IOException e) {
					throw ExceptionUtils.unchecked(e);
				}
			});
			registerShutdownHook();
			return (FileQueue<E>) queue;
		}

		/**
		 * 注册程序退出时的关闭钩子，全局只注册一次。
		 */
		private void registerShutdownHook() {
			if (!SHUTDOWN_HOOK_REGISTERED.compareAndSet(false, true)) {
				return;
			}
			Runtime.getRuntime().addShutdownHook(new Thread(() -> CACHE.forEach((k, v) -> {
				try {
					v.close();
					log.debug("队列停止，清理资源:{}", k);
				} catch (Exception e) {
					log.error("程序退出关闭文件异常, path:{}", k, e);
				}
			}), "FileQueueShutdown"));
		}
	}

}
