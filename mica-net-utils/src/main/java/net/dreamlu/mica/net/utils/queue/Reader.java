package net.dreamlu.mica.net.utils.queue;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * 读取器
 *
 * @param <E> 泛型
 * @author leon
 */
final class Reader<E> extends Mapped {
	static final String NAME = "data.read";
	private static final Logger log = LoggerFactory.getLogger(Reader.class);
	/**
	 * Grow后，将已读完的文件放入队列。
	 * tick后，如果队列有文件，则执行清理
	 */
	private final BlockingQueue<Path> clearQueue = new LinkedBlockingQueue<>(12);
	private final Path path;
	private final long mfs;
	private final long mds;
	private final ReentrantLock lock = new ReentrantLock();
	/**
	 * 队列所属的 FileQueue，数据损坏时用来作废整个队列。
	 */
	private final FileQueue<E> owner;
	Writer<E> writer;

	long dataIdx;
	private volatile boolean stopped = false;
	/**
	 * 读取器是否已关闭。
	 */
	private volatile boolean closed = false;
	/**
	 * 数据是否已损坏，损坏后队列不可再用。
	 */
	private volatile boolean corrupted = false;
	private OffsetFile offset;
	private long offsetIdx;
	private long offsetName;
	private DataFile data;
	private long dataName;
	private long maxDataIdx;
	private long maxOffsetIdx;

	public Reader(Path path, long mfs, long mds, Writer<E> writer, FileQueue<E> owner) throws IOException {
		super(path.resolve(NAME), 0, 8);
		this.path = path;
		this.mfs = mfs;
		this.mds = mds;
		this.writer = writer;
		this.owner = owner;

		this.dataIdx = readCurrentDataIndex();
		this.offset = initOffsetMapped();
		this.offsetIdx = readCurrentOffsetIndex();
		this.data = initDataMapped();
		this.maxDataIdx = readMaxDataIndex();

		startCleanThread();
	}

	public E take(Function<byte[], E> mapper) throws InterruptedException {
		E poll;
		while ((poll = poll(mapper)) == null) {
			while (offsetIdx >= writer.offsetIdx) {
				writer.waiting();
			}
		}
		return poll;
	}

	public E poll(Function<byte[], E> mapper) {
		lock.lock();
		try {
			byte[] bytes = poll0();
			if (bytes == null) {
				return null;
			}
			dataIdx += 1;
			buffer.putLong(dataIdx);
			buffer.flip();
			return mapper.apply(bytes);
		} finally {
			lock.unlock();
		}
	}

	private byte[] poll0() {
		if (corrupted) {
			// 队列已因数据损坏被作废，不能再返回数据，否则会把脏数据当成正常数据交给业务
			throw new IllegalStateException("文件队列数据已损坏，无法继续读取");
		}
		if (closed || offset == null) {
			// 队列已关闭：这里不能静默返回 null，否则调用方会误判成「队列里没有数据」
			throw new IllegalStateException("文件队列已关闭");
		}
		if (offsetIdx >= writer.offsetIdx) {
			return null; // 越界
		}
		if (dataIdx >= maxDataIdx) {
			nextOffset(); // 读下个偏移量文件
		}
		long cur = offset.read();
		if (cur > maxOffsetIdx) {
			nextData(); // 读下个数据文件
		}
		long length = cur - offsetIdx; // 计算数据长度
		if (length < 0 || length > mds) {
			// 记录长度非法：文件损坏，或者是由旧版本（写入侧没有长度校验）写入的超长记录。
			// 这里选择「作废整个队列」而不是「抛错但游标不动」：
			// 抛错但游标不动会让调用方反复读到同一条坏记录，队列从此永久卡死；
			// 而跳过坏记录需要同步推进数据文件的读指针，越界记录还可能跨越数据文件，
			// 很容易把后续记录一起读错位，代价更大。
			// 所以直接标记队列损坏、关闭资源并抛异常，让调用方明确感知。
			corrupted = true;
			log.error("文件队列记录长度非法，队列已作废, len:{}, max:{}, path:{}", length, mds, path);
			owner.invalidate();
			throw new IllegalStateException("文件队列数据损坏, 记录长度: " + length + ", 最大长度: " + mds);
		}
		int len = (int) length;
		byte[] buf = new byte[len];
		data.read(buf, len); // 读数据到buf
		offsetIdx += len; // 偏移量移位
		return buf;
	}

	private void nextData() {
		try {
			Path nextFile = pathname(path, offsetIdx, DataFile.EXTENSION);
			data.close();
			maxOffsetIdx = offsetIdx + mfs;
			data = new DataFile(nextFile, 0, mfs);
			// 上一个文件放入清理队列
			clearQueue.put(pathname(path, dataName, DataFile.EXTENSION));
			dataName = offsetIdx;
			log.debug("读取下一个数据文件: {}", nextFile);
		} catch (Exception e) {
			throw new IllegalStateException("创建读取日志文件映射地址异常", e);
		}
	}

	private void nextOffset() {
		try {
			Path nextFile = pathname(path, dataIdx, OffsetFile.EXTENSION);
			if (Files.notExists(nextFile)) {
				throw new IllegalArgumentException("文件不存在！- " + nextFile);
			}
			offset.close();
			maxDataIdx += mfs / 8;
			offset = new OffsetFile(nextFile, 0, mfs);
			// 上一个文件放入清理队列
			clearQueue.put(pathname(path, offsetName, OffsetFile.EXTENSION));
			offsetName = dataIdx;
			log.debug("读取下一个偏移量文件:{}", nextFile);
		} catch (Exception e) {
			throw new IllegalStateException("创建数据偏移量文件映射地址异常", e);
		}
	}

	private DataFile initDataMapped() throws IOException {
		dataName = DataFile.name(path, offsetIdx, mfs);
		if (dataName < 0 || offsetIdx - dataName > mfs) {
			throw new IOException("文件偏移量异常, 获取的数据文件: " + dataName + ", 当前需要写入的偏移量: " + offsetIdx);
		}
		Path pathname = pathname(path, dataName, DataFile.EXTENSION);
		if (dataIdx != 0 && Files.notExists(pathname)) {
			throw new FileNotFoundException("文件不存在！" + pathname);
		}
		maxOffsetIdx = dataName + mfs;
		//最大offset减去上个文件最大的offset等于当前文件开始写的offset
		return new DataFile(pathname, offsetIdx - dataName, dataName + mfs - offsetIdx);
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
		offsetName = name;
		if (dataIdx != 0 && dataIdx * 8 % mfs == 0) {
			return new OffsetFile(pathname, mfs, 0);
		}
		return new OffsetFile(pathname, dataIdx * 8 % mfs, mfs - (dataIdx * 8 % mfs));
	}

	private long readCurrentDataIndex() {
		long idx;
		if (newed) { // 新data.read，写数据下标 （首读）
			buffer.putLong(idx = writer.dataIdx);
			log.debug("首次读取:{}", path);
		} else {
			idx = buffer.getLong(); // 读数据
			log.debug("继续读取:{}", path);
		}
		buffer.flip();
		return idx;
	}

	private long readMaxDataIndex() {
		return (dataIdx == 0 || dataIdx % (mfs / 8) != 0
			? (dataIdx / (mfs / 8) + 1)
			: dataIdx / (mfs / 8)) * (mfs / 8);
	}

	private void startCleanThread() {
		Thread thread = new Thread(() -> {
			while (!stopped) {
				try {
					Path consumed = clearQueue.poll(1, java.util.concurrent.TimeUnit.SECONDS);
					if (consumed != null) {
						Files.deleteIfExists(consumed);
						log.debug("已读并删除：{}", consumed);
					}
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					break;
				} catch (IOException e) {
					log.error(e.getMessage(), e);
				}
			}
			// 清理剩余队列中的文件
			clearQueue.forEach(consumed -> {
				try {
					Files.deleteIfExists(consumed);
					log.debug("关闭时删除：{}", consumed);
				} catch (IOException e) {
					log.error(e.getMessage(), e);
				}
			});
		});
		thread.setDaemon(true);
		thread.setName("FileQueueClear");
		thread.start();
	}

	@Override
	public void close() throws IOException {
		lock.lock();
		try {
			if (closed) {
				return; // 重复关闭直接返回，close 必须幂等
			}
			closed = true;
			stopped = true;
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
