package io.github.devoracode.feignauth.oauth2.lock;

import ch.qos.logback.classic.Level;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import io.github.devoracode.feignauth.feign.LogCaptures;
import io.lettuce.core.cluster.SlotHash;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisLockProviderTest {

	private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);

	@SuppressWarnings("unchecked")
	private final ValueOperations<String, String> valueOperations = mock(ValueOperations.class);

	private final RedisLockProvider provider = new RedisLockProvider(this.redisTemplate,
			new FeignAuthProperties.Redis());

	@Test
	@SuppressWarnings("unchecked")
	void returnsCallableResultAndUnlocksOnSuccess() {
		when(this.redisTemplate.opsForValue()).thenReturn(this.valueOperations);
		when(this.valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
				.thenReturn(true);

		assertThat(this.provider.execute("svc:client", () -> "token")).isEqualTo("token");
		verify(this.valueOperations).setIfAbsent(eq("feign-auth:lock:svc:client"), anyString(),
				eq(30L), eq(TimeUnit.SECONDS));
	}

	@Test
	void clusterLockSharesTheTokenSlotAndPassesItsOwnerToTheCallback() {
		when(this.redisTemplate.execute(any(RedisCallback.class))).thenAnswer(invocation -> {
			RedisCallback<?> callback = invocation.getArgument(0);
			return callback.doInRedis(mock(RedisClusterConnection.class));
		});
		when(this.redisTemplate.opsForValue()).thenReturn(this.valueOperations);
		when(this.valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class))).thenReturn(true);

		this.provider.executeWithOwner("svc:client", (lockKey, owner) -> {
			assertThat(SlotHash.getSlot(lockKey)).isEqualTo(SlotHash.getSlot("feign-auth:token:svc:client"));
			verify(this.valueOperations).setIfAbsent(lockKey, owner, 30L, TimeUnit.SECONDS);
			return null;
		});
	}

	@ParameterizedTest
	@ValueSource(ints = {0, 1})
	void respectsConfiguredLockTtlAndRetryLimit(int maxRetries) {
		FeignAuthProperties.Cache cache = new FeignAuthProperties.Cache();
		FeignAuthProperties.Redis redis = cache.getRedis();
		redis.setLockMaxRetries(maxRetries);
		redis.setLockTtlSeconds(45L);
		RedisLockProvider configuredProvider = new RedisLockProvider(this.redisTemplate, redis);
		when(this.redisTemplate.opsForValue()).thenReturn(this.valueOperations);
		when(this.valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
				.thenReturn(false, false, true);

		assertThatThrownBy(() -> configuredProvider.execute("svc:client", () -> "token"))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Failed to acquire lock for key: svc:client");
		verify(this.valueOperations, times(maxRetries + 1)).setIfAbsent(eq("feign-auth:lock:svc:client"),
				anyString(), eq(45L), eq(TimeUnit.SECONDS));
	}

	@Test
	@SuppressWarnings("unchecked")
	void stopsRetryingWhenConfiguredWaitTimeoutIsReached() {
		FeignAuthProperties.Cache cache = new FeignAuthProperties.Cache();
		cache.getRedis().setLockWaitTimeout(Duration.ofMillis(120L));
		cache.getRedis().setLockMaxRetries(1_000);
		RedisLockProvider configuredProvider = new RedisLockProvider(this.redisTemplate, cache.getRedis());
		when(this.redisTemplate.opsForValue()).thenReturn(this.valueOperations);
		when(this.valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
				.thenReturn(false);

		long startedAt = System.nanoTime();
		assertThatThrownBy(() -> configuredProvider.execute("svc:client", () -> "token"))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Failed to acquire lock for key: svc:client");
		long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

		assertThat(elapsedMillis).isLessThan(1_000L);
		verify(this.valueOperations, org.mockito.Mockito.atLeastOnce()).setIfAbsent(
				eq("feign-auth:lock:svc:client"), anyString(), eq(30L), eq(TimeUnit.SECONDS));
	}

	@Test
	void slowSuccessfulAcquisitionAfterDeadlineDoesNotRunCallableAndReleasesLock() {
		FeignAuthProperties.Cache cache = new FeignAuthProperties.Cache();
		cache.getRedis().setLockWaitTimeout(Duration.ofMillis(100L));
		AtomicLong clock = new AtomicLong();
		RedisLockProvider configuredProvider = new RedisLockProvider(this.redisTemplate, cache.getRedis(),
				clock::get);
		when(this.redisTemplate.opsForValue()).thenReturn(this.valueOperations);
		when(this.valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
				.thenAnswer(invocation -> {
					// 模拟 Redis 命令在等待预算耗尽后才返回，而且它最终拿到了锁
					clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(101L));
					return true;
				});
		AtomicBoolean callbackRan = new AtomicBoolean();

		assertThatThrownBy(() -> configuredProvider.execute("svc:client", () -> {
			callbackRan.set(true);
			return "token";
		}))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Failed to acquire lock for key: svc:client");

		assertThat(callbackRan).isFalse();
		// 迟到的 SETNX 已经产生了持有者，必须按 UUID 原子释放，不能留给业务回调
		verify(this.redisTemplate).execute(any(RedisScript.class),
				eq(Collections.singletonList("feign-auth:lock:svc:client")), anyString());
	}

	@Test
	void slowFailedAcquisitionAfterDeadlineDoesNotIssueAnotherRedisCommand() {
		FeignAuthProperties.Cache cache = new FeignAuthProperties.Cache();
		cache.getRedis().setLockWaitTimeout(Duration.ofMillis(100L));
		cache.getRedis().setLockMaxRetries(1_000);
		AtomicLong clock = new AtomicLong();
		RedisLockProvider configuredProvider = new RedisLockProvider(this.redisTemplate, cache.getRedis(),
				clock::get);
		when(this.redisTemplate.opsForValue()).thenReturn(this.valueOperations);
		when(this.valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
				.thenAnswer(invocation -> {
					// 命令耗时超过整个等待预算，结果仍是未拿到锁
					clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(101L));
					return false;
				});
		AtomicBoolean callbackRan = new AtomicBoolean();

		assertThatThrownBy(() -> configuredProvider.execute("svc:client", () -> {
			callbackRan.set(true);
			return "token";
		}))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Failed to acquire lock for key: svc:client");

		assertThat(callbackRan).isFalse();
		verify(this.valueOperations, times(1)).setIfAbsent(eq("feign-auth:lock:svc:client"),
				anyString(), eq(30L), eq(TimeUnit.SECONDS));
	}

	@Test
	@SuppressWarnings("unchecked")
	void lockAcquisitionFailureIsReportedAsAcquisitionNotExecution() {
		when(this.redisTemplate.opsForValue()).thenReturn(this.valueOperations);
		when(this.valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
				.thenThrow(new IllegalStateException("redis down"));

		// 锁根本没拿到：消息必须是「取锁失败」，不能读成「回调执行失败」
		assertThatThrownBy(() -> this.provider.execute("svc:client", () -> "token"))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasMessage("Failed to acquire lock for key: svc:client")
				.hasCauseInstanceOf(IllegalStateException.class);
		// 没拿到锁就不该尝试解锁
		verify(this.redisTemplate, org.mockito.Mockito.never()).execute(any(RedisScript.class),
				any(List.class), any());
	}

	@Test
	@SuppressWarnings("unchecked")
	void leaseExpiryIsWarnedEvenWhenTheCallableThrows() {
		FeignAuthProperties.Cache cache = new FeignAuthProperties.Cache();
		cache.getRedis().setLockTtlSeconds(1L);
		AtomicLong clock = new AtomicLong();
		RedisLockProvider clockedProvider = new RedisLockProvider(this.redisTemplate, cache.getRedis(),
				clock::get);
		when(this.redisTemplate.opsForValue()).thenReturn(this.valueOperations);
		when(this.valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
				.thenReturn(true);

		LogCaptures logs = LogCaptures.attach(RedisLockProvider.class);
		try {
			// 回调执行期间时钟前进 2s（超过 1s 租期）后抛业务异常：
			// 锁已可能在回调中途到期，这条 WARN 不能只在成功路径记
			assertThatThrownBy(() -> clockedProvider.execute("svc:client", () -> {
				clock.addAndGet(TimeUnit.SECONDS.toNanos(2L));
				throw new IllegalArgumentException("business failure");
			})).isInstanceOf(FeignAuthTokenException.class)
					.hasCauseInstanceOf(IllegalArgumentException.class);

			assertThat(logs.contains(Level.WARN, "exceeded lock TTL")).isTrue();
		}
		finally {
			logs.detach();
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void configurationErrorIsPropagatedWithoutWrappingAndTheLockIsReleased() {
		when(this.redisTemplate.opsForValue()).thenReturn(this.valueOperations);
		when(this.valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
				.thenReturn(true);
		FeignAuthConfigurationException original = new FeignAuthConfigurationException("missing token-url");

		assertThatThrownBy(() -> this.provider.execute("svc:client", () -> {
			throw original;
		})).isSameAs(original);
		verify(this.redisTemplate).execute(any(RedisScript.class),
				eq(Collections.singletonList("feign-auth:lock:svc:client")), anyString());
	}

	@Test
	@SuppressWarnings("unchecked")
	void unlockFailureDoesNotMaskCallableException() {
		when(this.redisTemplate.opsForValue()).thenReturn(this.valueOperations);
		when(this.valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
				.thenReturn(true);
		when(this.redisTemplate.execute(any(RedisScript.class), any(List.class), any()))
				.thenThrow(new IllegalStateException("redis down"));

		assertThatThrownBy(() -> this.provider.execute("svc:client", () -> {
			throw new IllegalArgumentException("business failure");
		}))
				.isInstanceOf(FeignAuthTokenException.class)
				.hasCauseInstanceOf(IllegalArgumentException.class)
				.hasStackTraceContaining("business failure");
	}

	@Test
	@SuppressWarnings("unchecked")
	void unlockFailureAfterSuccessfulCallStillReturnsResult() {
		when(this.redisTemplate.opsForValue()).thenReturn(this.valueOperations);
		when(this.valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
				.thenReturn(true);
		when(this.redisTemplate.execute(any(RedisScript.class), any(List.class), any()))
				.thenThrow(new IllegalStateException("redis down"));

		assertThat(this.provider.execute("svc:client", () -> "token")).isEqualTo("token");
	}

	@Test
	void jitterStillAppliesAfterTheBackoffBaseIsCapped() {
		// 旧实现把抖动叠在封顶之前再整体截断：基准一旦封顶，间隔就退化成固定的 400ms，
		// 多实例会在同一时刻重试——恰好抹掉了抖动的意义
		long min = Long.MAX_VALUE;
		long max = Long.MIN_VALUE;
		for (int i = 0; i < 1000; i++) {
			long interval = RedisLockProvider.nextRetryInterval(400L);
			min = Math.min(min, interval);
			max = Math.max(max, interval);
		}

		assertThat(min).isGreaterThanOrEqualTo(300L);
		assertThat(max).isLessThanOrEqualTo(500L);
		// 抖动必须真的生效：采样足够多次后必然覆盖到上下界附近
		assertThat(min).isLessThan(375L);
		assertThat(max).isGreaterThan(425L);
	}

	@Test
	void backoffDoublesUntilItReachesTheBaseCap() {
		assertThat(RedisLockProvider.nextRetryInterval(50L)).isBetween(75L, 125L);
		assertThat(RedisLockProvider.nextRetryInterval(100L)).isBetween(150L, 250L);
	}

}
