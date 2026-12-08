package io.github.devoracode.feignauth.oauth2.lock;

import ch.qos.logback.classic.Level;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import io.github.devoracode.feignauth.feign.LogCaptures;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalLockProviderTest {

	private final LocalLockProvider provider = new LocalLockProvider();

	@Test
	void serializesConcurrentCallsForSameKey() throws Exception {
		int threads = 8;
		int incrementsPerThread = 500;
		AtomicInteger counter = new AtomicInteger();
		ExecutorService executor = Executors.newFixedThreadPool(threads);
		try {
			CountDownLatch start = new CountDownLatch(1);
			Future<?>[] futures = new Future<?>[threads];
			for (int i = 0; i < threads; i++) {
				futures[i] = executor.submit(() -> {
					start.await();
					for (int j = 0; j < incrementsPerThread; j++) {
						provider.execute("svc:client", () -> counter.getAndIncrement());
					}
					return null;
				});
			}
			start.countDown();
			for (Future<?> future : futures) {
				future.get(30, TimeUnit.SECONDS);
			}
		}
		finally {
			executor.shutdownNow();
		}
		assertThat(counter.get()).isEqualTo(threads * incrementsPerThread);
	}

	@Test
	void blocksSecondCallerUntilFirstReleasesSameKey() throws Exception {
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger secondDone = new AtomicInteger();
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			executor.submit(() -> provider.execute("key", () -> {
				entered.countDown();
				release.await();
				return null;
			}));
			assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

			executor.submit(() -> provider.execute("key", () -> secondDone.incrementAndGet()));
			Thread.sleep(200L);
			assertThat(secondDone.get()).isZero();

			release.countDown();
			long deadline = System.currentTimeMillis() + 5_000L;
			while (secondDone.get() == 0 && System.currentTimeMillis() < deadline) {
				Thread.sleep(20L);
			}
			assertThat(secondDone.get()).isEqualTo(1);
		}
		finally {
			executor.shutdownNow();
		}
	}

	@Test
	void wrapsCallableFailure() {
		assertThatThrownBy(() -> this.provider.execute("key", () -> {
			throw new IllegalStateException("boom");
		}))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessageContaining("key")
				.hasCauseInstanceOf(IllegalStateException.class);
	}

	@Test
	void releasesLockAfterCallableFailure() {
		assertThatThrownBy(() -> this.provider.execute("key", () -> {
			throw new IllegalStateException("boom");
		})).isInstanceOf(FeignAuthTokenException.class);

		assertThat(this.provider.execute("key", () -> "ok")).isEqualTo("ok");
	}

	@Test
	void failsFastInsteadOfBlockingForeverWhenTheWaitTimeoutExpires() throws Exception {
		LocalLockProvider shortWaitProvider = new LocalLockProvider(100L);
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			executor.submit(() -> shortWaitProvider.execute("key", () -> {
				entered.countDown();
				release.await();
				return null;
			}));
			assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

			assertThatThrownBy(() -> shortWaitProvider.execute("key", () -> "second"))
					.isInstanceOf(FeignAuthTokenException.class)
					.hasMessage("Failed to acquire lock for key: key");
		}
		finally {
			release.countDown();
			executor.shutdownNow();
		}
	}

	@Test
	void differentKeysNeverBlockEachOther() throws Exception {
		// 分段锁下这两个 key 可能落到同一段；按 key 建锁后彼此完全独立
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			executor.submit(() -> provider.execute("svc-a:client", () -> {
				entered.countDown();
				release.await();
				return null;
			}));
			assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

			assertThat(provider.execute("svc-b:client", () -> "ok")).isEqualTo("ok");
		}
		finally {
			release.countDown();
			executor.shutdownNow();
		}
	}

	@Test
	void releasesLockEntryOnceNoCallerUsesTheKey() {
		assertThat(provider.trackedKeyCount()).isZero();

		provider.execute("key", () -> "ok");
		assertThat(provider.trackedKeyCount()).isZero();

		assertThatThrownBy(() -> provider.execute("key", () -> {
			throw new IllegalStateException("boom");
		})).isInstanceOf(FeignAuthTokenException.class);
		assertThat(provider.trackedKeyCount()).isZero();
	}

	@Test
	void keepsLockEntryWhileCallersAreStillWaiting() throws Exception {
		LocalLockProvider shortWaitProvider = new LocalLockProvider(5_000L);
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Future<?> first = executor.submit(() -> shortWaitProvider.execute("key", () -> {
				entered.countDown();
				release.await();
				return null;
			}));
			assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
			assertThat(shortWaitProvider.trackedReferences("key")).isEqualTo(1);

			Future<?> second = executor.submit(() -> shortWaitProvider.execute("key", () -> "second"));
			// 等待线程完成 retain 后引用计数为 2：持锁线程释放时条目仍被排队线程引用
			long deadline = System.currentTimeMillis() + 5_000L;
			while (shortWaitProvider.trackedReferences("key") < 2 && System.currentTimeMillis() < deadline) {
				Thread.sleep(10L);
			}
			assertThat(shortWaitProvider.trackedReferences("key")).isEqualTo(2);

			release.countDown();
			assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo("second");
			// 第一个线程 unlock 后可能还没走到 release，等它结束再断言条目已回收
			first.get(5, TimeUnit.SECONDS);
			assertThat(shortWaitProvider.trackedKeyCount()).isZero();
		}
		finally {
			release.countDown();
			executor.shutdownNow();
		}
	}

	@Test
	void warnsWhenCallableHoldsTheLockLongerThanTheLimit() throws Exception {
		LocalLockProvider shortHoldProvider = new LocalLockProvider(5_000L, 50L);
		LogCaptures captures = LogCaptures.attach(LocalLockProvider.class);
		try {
			shortHoldProvider.execute("slow-key", () -> {
				Thread.sleep(120L);
				return null;
			});

			assertThat(captures.count(Level.WARN)).isEqualTo(1L);
			assertThat(captures.contains(Level.WARN, "slow-key")).isTrue();
		}
		finally {
			captures.detach();
		}
	}

	@Test
	void doesNotWarnWhenCallableIsFast() {
		LogCaptures captures = LogCaptures.attach(LocalLockProvider.class);
		try {
			provider.execute("fast-key", () -> "ok");
			assertThat(captures.count(Level.WARN)).isZero();
		}
		finally {
			captures.detach();
		}
	}

}
