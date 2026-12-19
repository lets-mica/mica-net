package net.dreamlu.mica.net.utils.queue;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * 文件写
 *
 * @param <E> 泛型
 * @author leon
 */
final class Writer<E> extends Mapped {
	static final String NAME = "data.write";
	private static final Logger log = LoggerFactory.getLogger(Writer.class);
	private final Path path;
	private final long mfs;
	private final long mds;
	private final ReentrantLock lock = new ReentrantLock();
	private final Condition condition;
	/**
	 * 队列是否已关闭。
	 */
	private volatile boolean closed = false;
	long dataIdx;
	long offsetIdx;
	private OffsetFile offset;
	private DataFile data;
	private long maxDataIdx;
	private long maxOffsetIdx;

	Writer(Path path, long mfs, long mds) throws IOException {
		super(path.resolve(NAME), 0, 8);
		this.path = path;
		this.mfs = mfs;
		this.mds = mds;

		condition = lock.newCondition();
		dataIdx = readCurrentDataIndex();
		offset = initOffsetMapped();
		offsetIdx = readCurrentOffsetIndex();
		data = initDataMapped();
		maxDataIdx = readMaxDataIndex();
	}

	void write(E element, Function<E, byte[]> mapper) {
		if (element == null) {
			throw new NullPointerException("文件队列数据不能为空！");
		}
		byte[] bytes = mapper.apply(element);
		// 长度校验统一放在 write(byte[]) 里，避免两个写入口的校验规则不一致
		this.write(bytes);
	}

	void write(byte[] bytes) {
		if (bytes == null) {
			throw new NullPointerException("文件队列数据不能为空！");
		}
		if (bytes.length > mds) {
			// 写入侧拦截超长数据，保证「写进去的记录一定读得出来」这个不变量。
			// 否则读端会因为长度越界抛错，而越界记录还可能把后续记录的边界全部带偏，
			// 队列数据将不可恢复地损坏。
			throw new IllegalArgumentException("数据超长, max: " + mds + ", cur: " + bytes.length);
		}
		lock.lock();
		try {
			writeData(bytes);
			condition.signalAll();
		} finally {
			lock.unlock();
		}
	}

	private void writeData(byte[] bytes) {
		if (data == null) {
			// 队列已关闭：这里不能静默丢弃，否则调用方以为写入成功，数据却凭空消失
			throw new IllegalStateException("文件队列已关闭");
		}
		long inc = offsetIdx + bytes.length; // 偏移量增加
		if (inc > maxOffsetIdx) {
			dataGrow();// 数据文件扩容
		}
		data.write(bytes); // 写入数据
		if (++dataIdx > maxDataIdx) {
			offsetGrow(); // 偏移量文件扩容
		}
		offset.write(inc); // 写入偏移量

		buffer.putLong(dataIdx); // 记录数据下标
		buffer.flip(); // 翻转为原状态 （可读）
		offsetIdx = inc; // 记录偏移
	}

	private void offsetGrow() {
		try {
			Path newFile = pathname(path, dataIdx - 1, OffsetFile.EXTENSION);
			offset.close();
			data.force();
			this.force();
			maxDataIdx += mfs / 8;
			offset = new OffsetFile(newFile, 0, mfs);
			log.debug("偏移量文件扩容:{}", newFile);
		} catch (Exception e) {
			throw new IllegalStateException("创建数据偏移量文件映射地址异常", e);
		}
	}

	private void dataGrow() {
		try {
			Path newFile = pathname(path, offsetIdx, DataFile.EXTENSION);
			data.close();
			offset.force();
			this.force();
			maxOffsetIdx = offsetIdx + mfs;
			data = new DataFile(newFile, 0, mfs);
			log.debug("数据文件扩容:{}", newFile);
		} catch (Exception e) {
			throw new IllegalStateException("创建数据文件映射地址异常", e);
		}
	}

	private long readCurrentDataIndex() {
		long idx = buffer.getLong();
		buffer.flip(); // 读复原 （可写）
		return idx;
	}

	private OffsetFile initOffsetMapped() throws IOException {
		long name = 0L;
		if (dataIdx != 0 && dataIdx % (mfs / 8) == 0) {
			name = dataIdx - mfs / 8;
		} else if (dataIdx % (mfs / 8) != 0) {
			name = dataIdx - dataIdx % (mfs / 8);
		}
		Path pathname = pathname(path, name, OffsetFile.EXTENSION);
		if (dataIdx != 0 && Files.notExists(pathname)) {
			throw new FileNotFoundException("程序有误,需要读的文件找不到,文件名:" + pathname);
		}
		// 刚好写完上次文件没有扩容的情况
		if (dataIdx != 0 && dataIdx * 8 % mfs == 0) {
			return new OffsetFile(pathname, mfs, 0);
		}
		return new OffsetFile(pathname, dataIdx * 8 % mfs, mfs - (dataIdx * 8 % mfs));
	}

	private long readCurrentOffsetIndex() throws IOException {
		if (dataIdx == 0) {
			return 0;
		}
		long pos = dataIdx * 8 % mfs - 8;
		if (dataIdx * 8 % mfs == 0) {
			pos = mfs - 8;
		}
		return offset.get(pos, 8);
	}

	private DataFile initDataMapped() throws IOException {
		long name = DataFile.name(path, offsetIdx, mfs);
		if (name < 0 || offsetIdx - name > mfs || offsetIdx < name) {
			throw new IOException("文件偏移量异常, 获取的数据文件: " + name + ", 当前需要写入的偏移量: " + offsetIdx);
		}
		Path pathname = pathname(path, name, DataFile.EXTENSION);
		if (dataIdx != 0 && Files.notExists(pathname)) {
			throw new FileNotFoundException("文件不存在！" + pathname);
		}
		maxOffsetIdx = name + mfs;
		//最大offset减去上个文件最大的offset等于当前文件开始写的offset
		return new DataFile(pathname, offsetIdx - name, name + mfs - offsetIdx);
	}

	private long readMaxDataIndex() {
		return (dataIdx == 0 || dataIdx % (mfs / 8) != 0
			? (dataIdx / (mfs / 8) + 1)
			: dataIdx / (mfs / 8)) * (mfs / 8);
	}

	void waiting() throws InterruptedException {
		lock.lock();
		try {
			if (closed) {
				// 队列已关闭，等待没有意义，直接抛异常让调用方感知
				throw new IllegalStateException("文件队列已关闭");
			}
			boolean interrupted = Thread.interrupted();
			try {
				condition.await();
			} catch (InterruptedException e) {
				interrupted = true;
				throw e;
			} finally {
				if (interrupted) {
					Thread.currentThread().interrupt();
				}
			}
		} finally {
			lock.unlock();
		}
	}

	@Override
	public void close() throws IOException {
		lock.lock();
		try {
			if (closed) {
				return; // 重复关闭直接返回，close 必须幂等
			}
			closed = true;
			// 唤醒等待中的读线程，让它感知队列已关闭，而不是一直挂着等数据
			condition.signalAll();
			try {
				super.close();
			} finally {
				closeResource(data);
				data = null;
				closeResource(offset);
				offset = null;
			}
		} finally {
			lock.unlock();
		}
	}

	/**
	 * 关闭底层映射文件，异常只记录不抛出，避免掩盖真正的关闭原因。
	 */
	private void closeResource(Mapped resource) {
		if (resource == null) {
			return;
		}
		try {
			resource.close();
		} catch (IOException e) {
			log.error("关闭文件映射资源异常", e);
		}
	}
}
