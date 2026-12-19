/*
	Apache License
	Version 2.0, January 2004
	http://www.apache.org/licenses/

	Copyright 2020 t-io

	Licensed under the Apache License, Version 2.0 (the "License");
	you may not use this file except in compliance with the License.
	You may obtain a copy of the License at

	  http://www.apache.org/licenses/LICENSE-2.0

	Unless required by applicable law or agreed to in writing, software
	distributed under the License is distributed on an "AS IS" BASIS,
	WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
	See the License for the specific language governing permissions and
	limitations under the License.
*/
package net.dreamlu.mica.net.core.task;

import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.core.ChannelContext.CloseCode;
import net.dreamlu.mica.net.core.TcpConst;
import net.dreamlu.mica.net.core.Tio;
import net.dreamlu.mica.net.core.TioConfig;
import net.dreamlu.mica.net.core.intf.Packet;
import net.dreamlu.mica.net.core.intf.TcpHandler;
import net.dreamlu.mica.net.core.ssl.SslHandler;
import net.dreamlu.mica.net.core.ssl.SslUtils;
import net.dreamlu.mica.net.utils.buffer.ByteBufferUtil;
import net.dreamlu.mica.net.utils.thread.pool.AbstractQueueRunnable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 发送任务抽象基类 - 提取 TCP/UDP 共享逻辑
 *
 * @author tanyaowu
 */
public abstract class AbstractSendRunnable extends AbstractQueueRunnable<Packet> {
	private static final Logger log = LoggerFactory.getLogger(AbstractSendRunnable.class);
	protected static final int MAX_CAPACITY_MIN = TcpConst.MAX_DATA_LENGTH - 1024;
	protected static final int MAX_CAPACITY_MAX = MAX_CAPACITY_MIN * 10;
	protected static final int MAX_BATCH_SIZE = 512;
	private static final int INITIAL_BATCH_CAPACITY = 32;
	// 共享字段
	protected final ChannelContext channelContext;
	protected final TioConfig tioConfig;
	protected final TcpHandler tioHandler;
	protected final Queue<Packet> msgQueue;
	protected Queue<Packet> forSendAfterSslHandshakeCompleted = null;
	/**
	 * 握手完成前暂存业务包时的锁。
	 * <p>
	 * 暂存（放入）与握手完成后的排空（取出）都在这把锁内完成，
	 * 避免"放入与排空交叉"导致业务包被永久滞留：排空一定发生在握手完成之后，
	 * 而暂存时的握手状态判断与放入是原子的，两者不会错开。
	 * </p>
	 */
	private final Object sslDeferredLock = new Object();
	/**
	 * 在途写结束后要执行的回调（{@link #registerAfterWrite(Runnable)} 注册）。
	 */
	protected final AtomicReference<Runnable> afterWriteCallback = new AtomicReference<>();

	public AbstractSendRunnable(ChannelContext channelContext, Executor executor) {
		this(channelContext, executor, new ConcurrentLinkedQueue<>());
	}

	public AbstractSendRunnable(ChannelContext channelContext, Executor executor, Queue<Packet> msgQueue) {
		super(executor);
		this.channelContext = channelContext;
		this.tioConfig = channelContext.tioConfig;
		this.tioHandler = tioConfig.getTioHandler();
		this.msgQueue = msgQueue;
	}

	/**
	 * 获取（必要时创建）握手完成前的暂存队列。
	 * <p>
	 * 只允许在持有 {@link #sslDeferredLock} 时调用：该队列的暂存与排空都靠这把锁保证原子，
	 * 对外暴露会导致「先判断握手状态、再入队」被拆开，业务包可能被永久滞留。
	 * </p>
	 *
	 * @param forceCreate 队列不存在时是否创建
	 * @return 暂存队列，可能为 null
	 */
	private Queue<Packet> deferredQueue(boolean forceCreate) {
		if (forSendAfterSslHandshakeCompleted == null && forceCreate) {
			forSendAfterSslHandshakeCompleted = new ConcurrentLinkedQueue<>();
		}
		return forSendAfterSslHandshakeCompleted;
	}

	/**
	 * SSL 握手未完成时，把需要加密的业务包暂存起来，等握手完成后再发送。
	 * <p>
	 * 握手未完成时不能加密业务数据：引擎此时只会产出握手记录，业务数据不会被消费，
	 * 直接发出去对端收到的是非法 TLS 记录。
	 * </p>
	 *
	 * @param packet 业务包
	 * @return true 表示已暂存（调用方不要再走正常发送路径）；false 表示握手已完成或该包无需加密，走正常发送路径
	 */
	public boolean deferIfSslHandshakeNotCompleted(Packet packet) {
		if (!SslUtils.needSslEncrypt(packet, tioConfig)) {
			// 已加密的包或非 SSL 连接，不需要暂存
			return false;
		}
		synchronized (sslDeferredLock) {
			SslHandler sslHandler = channelContext.getSslHandler();
			if (sslHandler == null || sslHandler.isHandshakeCompleted()) {
				return false;
			}
			deferredQueue(true).add(packet);
			return true;
		}
	}

	/**
	 * 取走并清空握手完成前暂存的业务包。
	 * <p>
	 * 与 {@link #deferIfSslHandshakeNotCompleted(Packet)} 用同一把锁，保证暂存与排空不会交叉。
	 * 取包与置空也必须在这把锁内一次完成：若分两步（先取包、再置空），中间入队的包会落在一个
	 * 再也不会被排空的队列里，等待发送完成的业务方（如 bSend）只能等到超时。
	 * </p>
	 *
	 * @return 暂存的业务包列表（可能为空）
	 */
	public List<Packet> takeDeferredPackets() {
		synchronized (sslDeferredLock) {
			List<Packet> packets = new ArrayList<>(2);
			Queue<Packet> deferred = forSendAfterSslHandshakeCompleted;
			if (deferred == null) {
				return packets;
			}
			forSendAfterSslHandshakeCompleted = null;
			Packet packet;
			while ((packet = deferred.poll()) != null) {
				packets.add(packet);
			}
			return packets;
		}
	}

	@Override
	public boolean addMsg(Packet packet) {
		if (this.isCanceled()) {
			log.info("{}, 任务已经取消，{}添加到发送队列失败", channelContext, packet.logstr());
			return false;
		}
		if (deferIfSslHandshakeNotCompleted(packet)) {
			return true;
		}
		return msgQueue.add(packet);
	}

	@Override
	public void clearMsgQueue() {
		Packet p;
		// 取走握手完成前暂存的包，否则暂存的包会被直接丢弃，
		// 等待该包发送完成的业务方（如 bSend）会一直等到超时
		List<Packet> deferred = takeDeferredPackets();
		while ((p = msgQueue.poll()) != null) {
			try {
				channelContext.processAfterSent(p, false);
			} catch (Throwable e) {
				log.error(e.getMessage(), e);
			}
		}
		for (Packet packet : deferred) {
			try {
				channelContext.processAfterSent(packet, false);
			} catch (Throwable e) {
				log.error(e.getMessage(), e);
			}
		}
	}

	/**
	 * 尝试抢占「正在写」状态。
	 * <p>
	 * 供关闭流程（如直写 TLS close_notify）使用：先查写状态、再发起写的两段式判断中间有窗口，
	 * 写线程可能恰好在此刻发起写，导致两者都调 {@code write()} 并撞上
	 * {@code WritePendingException}。用 CAS 抢占后，框架的写任务会因写状态被占用而主动让路。
	 * </p>
	 * <p>
	 * 默认返回 false：没有写状态机的实现（如 UDP）不支持直写，关闭流程据此跳过 close_notify，
	 * 而不是盲目抢占后与框架的写路径并发。
	 * </p>
	 *
	 * @return true 表示抢占成功，调用方必须在写结束后调用 {@link #finishWriting()}
	 */
	public boolean tryStartWriting() {
		return false;
	}

	/**
	 * 释放 {@link #tryStartWriting()} 抢占的写状态
	 */
	public void finishWriting() {
	}

	/**
	 * 编码数据包
	 *
	 * @param packet 包
	 * @return 编码后的缓冲区；编码失败时返回 null（此时已通知发送方）
	 */
	protected ByteBuffer getByteBuffer(Packet packet) {
		try {
			ByteBuffer byteBuffer = packet.getPreEncodedByteBuffer();
			if (byteBuffer == null) {
				byteBuffer = tioHandler.encode(packet, tioConfig, channelContext);
			}
			if (!byteBuffer.hasRemaining()) {
				byteBuffer.flip();
			}
			return byteBuffer;
		} catch (Exception e) {
			log.error(packet.logstr(), e);
			// 编码失败：包发不出去，通知发送方，
			// 否则等待发送完成的业务方（如 bSend 的 CountDownLatch）只能空耗到超时
			notifySendFailed(packet);
			return null;
		}
	}

	/**
	 * 通知发送方：这些包没能发出去。
	 * <p>
	 * 包在发送链路上任何环节被丢弃时都要调用一次，否则等待发送完成的业务方
	 * （如 {@code Tio.bSend} 的 CountDownLatch）永远等不到，只能空耗到超时。
	 * </p>
	 * <p>
	 * 只能在包已经从发送队列取出、确定不会再被写出去时调用：
	 * 重新入队的包不算失败，之后还会被正常发送。
	 * </p>
	 *
	 * @param packets 单个 {@link Packet} 或包列表
	 */
	protected void notifySendFailed(Object packets) {
		if (packets instanceof Packet) {
			notifySendFailed((Packet) packets);
		} else if (packets instanceof Collection) {
			for (Object packet : (Collection<?>) packets) {
				if (packet instanceof Packet) {
					notifySendFailed((Packet) packet);
				}
			}
		}
	}

	/**
	 * 通知单个包发送失败
	 *
	 * @param packet 包
	 */
	private void notifySendFailed(Packet packet) {
		try {
			channelContext.processAfterSent(packet, false);
		} catch (Throwable e) {
			log.error("{}, 通知发送失败时发生异常:{}", channelContext, packet.logstr(), e);
		}
	}

	/**
	 * SSL 加密处理
	 */
	protected ByteBuffer encryptIfNeeded(ByteBuffer byteBuffer, Packet packet, boolean isSsl) {
		if (isSsl && !packet.isSslEncrypted()) {
			try {
				return channelContext.getSslHandler().encrypt(byteBuffer);
			} catch (SSLException e) {
				log.error("{}, 进行SSL加密时发生了异常", channelContext, e);
				Tio.close(channelContext, "进行SSL加密时发生了异常", CloseCode.SSL_ENCRYPTION_ERROR);
				return null;
			}
		}
		return byteBuffer;
	}

	/**
	 * 批量 SSL 加密（SSL 需要合并 ByteBuffer，无 SSL 时保持数组以支持 gather write）
	 */
	protected ByteBuffer[] encryptBatchIfNeeded(ByteBuffer[] byteBuffers, boolean isSsl, boolean needSslEncrypted) {
		if (isSsl && needSslEncrypted) {
			// SSL 加密需要合并为单个 ByteBuffer
			ByteBuffer mergedBuffer = ByteBufferUtil.combine(byteBuffers);
			try {
				return new ByteBuffer[]{channelContext.getSslHandler().encrypt(mergedBuffer)};
			} catch (SSLException e) {
				log.error("{}, 进行SSL加密时发生了异常", channelContext, e);
				Tio.close(channelContext, "进行SSL加密时发生了异常", CloseCode.SSL_ENCRYPTION_ERROR);
				return null;
			}
		}
		return byteBuffers;
	}

	/**
	 * 批量收集数据包并编码（TCP 使用 ByteBuffer[] gather write）
	 *
	 * @param firstPacket 已从队列取出的首个数据包
	 * @param isSsl       是否启用 SSL
	 * @return 批量编码结果
	 */
	protected BatchEncodeResult batchEncode(Packet firstPacket, boolean isSsl) {
		Packet packet = firstPacket;
		List<Packet> packets = new ArrayList<>(INITIAL_BATCH_CAPACITY);
		List<ByteBuffer> byteBuffers = new ArrayList<>(INITIAL_BATCH_CAPACITY);
		int allBytebufferCapacity = 0;
		// 批内的加密状态必须由「第一个成功编码的包」决定：
		// 首包可能编码失败被跳过（见下方 continue），它的加密标记未必与实际入批的包一致，
		// 若沿用首包的标记会把已加密的包再加密一次（明文漏加密/密文被二次加密）。
		Boolean sslEncrypted = null;
		boolean needSslEncrypted = false;

		while (packet != null) {
			ByteBuffer byteBuffer = getByteBuffer(packet);

			if (byteBuffer == null) {
				// 编码失败的包已在 getByteBuffer 内通知发送方，跳过它继续取下一个
				packet = msgQueue.poll();
				continue;
			}

			if (sslEncrypted == null) {
				// 第一个成功编码的包决定本批的加密状态
				sslEncrypted = packet.isSslEncrypted();
				needSslEncrypted = isSsl && !sslEncrypted;
			}

			packets.add(packet);
			byteBuffers.add(byteBuffer);
			allBytebufferCapacity += byteBuffer.remaining();

			if (packets.size() >= MAX_BATCH_SIZE || allBytebufferCapacity >= MAX_CAPACITY_MAX) {
				break;
			}

			if (isSsl) {
				// SSL 批次只能包含相同加密状态的数据包，避免明文漏加密或密文被二次加密。
				Packet nextPacket = msgQueue.peek();
				if (nextPacket == null || sslEncrypted != nextPacket.isSslEncrypted()) {
					break;
				}
			}
			packet = msgQueue.poll();
		}

		if (allBytebufferCapacity == 0) {
			// 这一批没有可发送的内容（都是空包），视为未发出，通知发送方
			notifySendFailed(packets);
			return null;
		}

		// 返回 ByteBuffer 数组，子类决定是使用 gather write（TCP）还是合并（UDP）
		ByteBuffer[] bufferArray = byteBuffers.toArray(new ByteBuffer[0]);
		return new BatchEncodeResult(bufferArray, packets, needSslEncrypted);
	}

	@Override
	public Queue<Packet> getMsgQueue() {
		return msgQueue;
	}

	/**
	 * 是否有写在途。
	 * <p>
	 * 默认没有：只有带写状态机的实现（TCP）会返回真实值。UDP 每次发送都是独立的
	 * {@code send()}，不存在「写挂起」的概念。
	 * </p>
	 *
	 * @return true 表示有写在途
	 */
	protected boolean isWriting() {
		return false;
	}

	/**
	 * 注册「在途写结束后执行」的回调。
	 * <p>
	 * 用于关闭流程：TLS close_notify 要直写 socket，但此刻可能还有框架的在途写，
	 * 抢不到写状态时把「稍后重试」挂在这里，等在途写结束（{@code onWriteCompleted}）后自动执行。
	 * 这样既不阻塞调用方线程，也不用直接放弃 close_notify。
	 * </p>
	 *
	 * @param callback 回调
	 * @return true 表示注册成功；false 表示已有回调注册（本次不生效）
	 */
	public boolean registerAfterWrite(Runnable callback) {
		return afterWriteCallback.compareAndSet(null, callback);
	}

	/**
	 * 释放写状态后继续调度发送队列。
	 * <p>
	 * 写状态释放时队列里可能还堆着包（如直写 TLS close_notify 期间），需要重新调度一次，
	 * 否则这些包要等到下一次 {@code Tio.send} 才会被带出去。
	 * </p>
	 */
	public void resumeSend() {
		if (!msgQueue.isEmpty() && !this.executed) {
			this.execute();
		}
	}

	/**
	 * 写操作结束回调。
	 * <p>
	 * 默认空实现：只有带写状态机的实现（TCP）才有「在途写」的概念。
	 * </p>
	 */
	public void onWriteCompleted() {
	}

	/**
	 * 是否还需要继续调度发送。
	 * <p>
	 * 有写在途时返回 false：此时包留在队列里是正常状态，写完成回调
	 * （{@code onWriteCompleted}）会负责下一次调度。若这里仍返回 true，
	 * {@code AbstractSynRunnable#run()} 末尾会立刻重新提交任务，而任务又会因为抢不到写状态
	 * 直接返回，形成空转。
	 * </p>
	 */
	@Override
	public boolean isNeededExecute() {
		return !isWriting() && super.isNeededExecute();
	}

	@Override
	public String toString() {
		return this.getClass().getSimpleName() + ':' + channelContext.toString();
	}

	@Override
	public String logstr() {
		return toString();
	}

	/**
	 * 发送单个数据包（子类实现）
	 */
	public abstract boolean sendPacket(Packet packet);

	/**
	 * 发送单个数据包（带 SSL 参数，子类实现）
	 *
	 * @param packet 数据包
	 * @param isSsl  是否启用 SSL
	 * @return 发送结果
	 */
	public abstract boolean sendPacket(Packet packet, boolean isSsl);

	/**
	 * 发送 ByteBuffer（子类实现）
	 */
	protected abstract void sendByteBuffer(ByteBuffer byteBuffer, Object packets);

	/**
	 * 批量编码结果
	 */
	protected static class BatchEncodeResult {
		public final ByteBuffer[] byteBuffers;
		public final List<Packet> packets;
		public final boolean needSslEncrypted;

		public BatchEncodeResult(ByteBuffer[] byteBuffers, List<Packet> packets, boolean needSslEncrypted) {
			this.byteBuffers = byteBuffers;
			this.packets = packets;
			this.needSslEncrypted = needSslEncrypted;
		}
	}
}
