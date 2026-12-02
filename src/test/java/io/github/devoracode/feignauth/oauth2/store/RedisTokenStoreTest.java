package io.github.devoracode.feignauth.oauth2.store;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.oauth2.OAuth2AccessToken;
import lombok.Getter;
import lombok.Setter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisTokenStoreTest {

	private static final long VALID_EXPIRE_AT = 4102444800000L;

	@Test
	void builtTemplateUsesStringSerializersForKeyAndValue() {
		RedisTokenStore store = new RedisTokenStore(mock(RedisConnectionFactory.class),
				new FeignAuthProperties.Redis());

		assertThat(store.getRedisTemplate()).isInstanceOf(StringRedisTemplate.class);
		assertThat(store.getRedisTemplate().getKeySerializer()).isInstanceOf(StringRedisSerializer.class);
		assertThat(store.getRedisTemplate().getValueSerializer()).isInstanceOf(StringRedisSerializer.class);
	}

	@Test
	void storedPayloadTypeMetadataDoesNotDriveInstantiation() {
		ProbeBean.INSTANTIATED.set(false);
		StringRedisTemplate redisTemplate = mockTemplateWithValues();
		String payload = "{\"@class\":\"" + ProbeBean.class.getName() + "\",\"flagged\":true}";
		when(redisTemplate.opsForValue().get("feign-auth:token:svc:client")).thenReturn(payload);
		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		// Redis 值可被第三方写入时，类型元数据不得决定实例化哪个类；坏值删除后由下次 put 重建
		assertThat(store.get("svc:client")).isNull();
		assertThat(ProbeBean.INSTANTIATED.get()).isFalse();
		verify(redisTemplate).delete("feign-auth:token:svc:client");
	}

	@Test
	void foreignJsonObjectIsRejectedAndRemovedInsteadOfReadAsEmptyToken() {
		StringRedisTemplate redisTemplate = mockTemplateWithValues();
		when(redisTemplate.opsForValue().get("feign-auth:token:svc:client")).thenReturn("{\"orderId\":\"A-1\"}");
		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		// 其他业务写在同一 key 上的 JSON 对象必须报错清理，不能读成字段全空的令牌
		assertThat(store.get("svc:client")).isNull();
		verify(redisTemplate).delete("feign-auth:token:svc:client");
	}

	@Test
	void putWritesPlainJsonWithoutTypeMetadataAndRoundTripsThroughGet() {
		StringRedisTemplate writeTemplate = mockTemplateWithValues();
		RedisTokenStore writeStore = new RedisTokenStore(writeTemplate, new FeignAuthProperties.Redis());

		writeStore.put("svc:client", token());

		ArgumentCaptor<String> jsonCaptor = ArgumentCaptor.forClass(String.class);
		verify(writeTemplate.opsForValue()).set(eq("feign-auth:token:svc:client"), jsonCaptor.capture(),
				eq(60L), eq(TimeUnit.SECONDS));
		String json = jsonCaptor.getValue();
		assertThat(json).doesNotContain("@class");

		StringRedisTemplate readTemplate = mockTemplateWithValues();
		when(readTemplate.opsForValue().get("feign-auth:token:svc:client")).thenReturn(json);
		RedisTokenStore readStore = new RedisTokenStore(readTemplate, new FeignAuthProperties.Redis());
		assertThat(readStore.get("svc:client")).isEqualTo(token());
	}

	@Test
	void legacyTypedEntryIsStillReadable() {
		StringRedisTemplate redisTemplate = mockTemplateWithValues();
		String legacy = "{\"@class\":\"io.github.devoracode.feignauth.oauth2.OAuth2AccessToken\","
				+ "\"accessToken\":\"t\",\"ttl\":60,\"expireAt\":" + VALID_EXPIRE_AT + "}";
		when(redisTemplate.opsForValue().get("feign-auth:token:svc:client")).thenReturn(legacy);
		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		assertThat(store.get("svc:client")).isEqualTo(token());
		verify(redisTemplate, never()).delete("feign-auth:token:svc:client");
	}

	@Test
	void badValueIsRemovedForStoreCleanup() {
		StringRedisTemplate redisTemplate = mockTemplateWithValues();
		when(redisTemplate.opsForValue().get("feign-auth:token:svc:client")).thenReturn("not json");
		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		assertThat(store.get("svc:client")).isNull();
		verify(redisTemplate).delete("feign-auth:token:svc:client");
	}

	@Test
	void putFallsBackToOneSecondWhenTtlIsZero() {
		StringRedisTemplate redisTemplate = mockTemplateWithValues();

		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());
		OAuth2AccessToken token = new OAuth2AccessToken();
		token.setAccessToken("t");
		token.setTtl(0L);

		store.put("svc:client", token);

		verify(redisTemplate.opsForValue()).set(eq("feign-auth:token:svc:client"),
				eq("{\"accessToken\":\"t\",\"ttl\":0,\"expireAt\":0}"), eq(1L), eq(TimeUnit.SECONDS));
	}

	@Test
	void putUsesTokenTtlWhenPositive() {
		StringRedisTemplate redisTemplate = mockTemplateWithValues();

		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());
		OAuth2AccessToken token = new OAuth2AccessToken();
		token.setAccessToken("t");
		token.setTtl(1740L);

		store.put("svc:client", token);

		verify(redisTemplate.opsForValue()).set(eq("feign-auth:token:svc:client"),
				eq("{\"accessToken\":\"t\",\"ttl\":1740,\"expireAt\":0}"), eq(1740L), eq(TimeUnit.SECONDS));
	}

	@Test
	void getReturnsNullAndRemovesKeyWhenValueFailsToDeserialize() {
		StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
		when(redisTemplate.opsForValue()).thenReturn(valueOperations);
		when(valueOperations.get("feign-auth:token:svc:client")).thenThrow(new SerializationException("bad json"));

		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		assertThat(store.get("svc:client")).isNull();
		verify(redisTemplate).delete("feign-auth:token:svc:client");
	}

	@Test
	void getReturnsTokenWhenJsonMatches() {
		StringRedisTemplate redisTemplate = mockTemplateWithValues();
		when(redisTemplate.opsForValue().get("feign-auth:token:svc:client"))
				.thenReturn("{\"accessToken\":\"t\",\"ttl\":60,\"expireAt\":" + VALID_EXPIRE_AT + "}");
		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		assertThat(store.get("svc:client")).isEqualTo(token());
	}

	@Test
	void getReturnsNullAndRemovesKeyWhenTokenIsExpired() {
		StringRedisTemplate redisTemplate = mockTemplateWithValues();
		when(redisTemplate.opsForValue().get("feign-auth:token:svc:client"))
				.thenReturn("{\"accessToken\":\"t\",\"ttl\":60,\"expireAt\":1}");
		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		assertThat(store.get("svc:client")).isNull();
		verify(redisTemplate).delete("feign-auth:token:svc:client");
	}

	@Test
	void getReturnsNullWithoutDeletingWhenKeyIsAbsentOrValueIsEmpty() {
		StringRedisTemplate redisTemplate = mockTemplateWithValues();
		when(redisTemplate.opsForValue().get("feign-auth:token:svc:client")).thenReturn(null, "");
		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		assertThat(store.get("svc:client")).isNull();
		assertThat(store.get("svc:client")).isNull();
		verify(redisTemplate, never()).delete("feign-auth:token:svc:client");
	}

	@Test
	void removeReportsNotRemovedWhenTemplateGivesNullResult() {
		StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
		when(redisTemplate.delete("feign-auth:token:svc:client")).thenReturn(null);

		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		assertThat(store.remove("svc:client")).isFalse();
	}

	@Test
	void removeReportsRemovedWhenTemplateGivesTrue() {
		StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
		when(redisTemplate.delete("feign-auth:token:svc:client")).thenReturn(Boolean.TRUE);

		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		assertThat(store.remove("svc:client")).isTrue();
	}

	private static StringRedisTemplate mockTemplateWithValues() {
		StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
		when(redisTemplate.opsForValue()).thenReturn(valueOperations);
		return redisTemplate;
	}

	private static OAuth2AccessToken token() {
		OAuth2AccessToken token = new OAuth2AccessToken();
		token.setAccessToken("t");
		token.setTtl(60L);
		token.setExpireAt(VALID_EXPIRE_AT);
		return token;
	}

	/** 仅用于证明「实例化哪个类由 Redis 里的字符串决定」 */
	@Getter
	@Setter
	public static class ProbeBean {

		static final AtomicBoolean INSTANTIATED = new AtomicBoolean();

		private boolean flagged;

		public ProbeBean() {
			INSTANTIATED.set(true);
		}

	}

}
