package io.github.devoracode.feignauth.oauth2.lock;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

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

}
