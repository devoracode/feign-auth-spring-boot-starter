package io.github.devoracode.feignauth.oauth2.store;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.oauth2.OAuth2AccessToken;
import io.github.devoracode.feignauth.oauth2.store.SharedEvictionTokenStore.EvictionResult;
import io.lettuce.core.cluster.SlotHash;
import lombok.Getter;
import lombok.Setter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisTokenStoreTest {

	private static final long VALID_EXPIRE_AT = 4102444800000L;
	private static final String REDIS_KEY = "feign-auth:token:svc:client";

	@ParameterizedTest
	@CsvSource({"feign-auth:,svc:client", "feign-auth:{app}:,svc:client", "feign-auth:,svc:{client}",
			"feign-auth:,svc:client}", "feign-auth:{}:,svc:client", "feign-auth:{,svc:client}"})
	void sharedEvictionKeepsTheExistingTokenKeyAndUsesTheSameClusterSlot(String prefix, String cacheKey) {
		StringRedisTemplate redisTemplate = mockTemplateWithValues();
		FeignAuthProperties.Redis config = new FeignAuthProperties.Redis();
		config.setKeyPrefix(prefix);
		RedisTokenStore store = new RedisTokenStore(redisTemplate, config);
		String hash = sha1Hex("used-token");
		when(redisTemplate.execute(any(RedisScript.class), any(), eq(hash), eq("30000"))).thenReturn(2L);

		assertThat(store.evict(cacheKey, "used-token", 30_000L)).isEqualTo(EvictionResult.SUPPRESSED);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<String>> keysCaptor = ArgumentCaptor.forClass(List.class);
		verify(redisTemplate).execute(any(RedisScript.class), keysCaptor.capture(), eq(hash), eq("30000"));
		List<String> keys = keysCaptor.getValue();
		assertThat(keys).hasSize(2);
		assertThat(keys.get(0)).isEqualTo(prefix + "token:" + cacheKey);
		assertThat(keys.get(1)).contains("eviction-cooldown:").isNotEqualTo(keys.get(0));
		assertThat(SlotHash.getSlot(keys.get(1))).isEqualTo(SlotHash.getSlot(keys.get(0)));
	}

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
		verifyConditionalCleanup(redisTemplate, payload);
	}

	@Test
	void foreignJsonObjectIsRejectedAndRemovedInsteadOfReadAsEmptyToken() {
		StringRedisTemplate redisTemplate = mockTemplateWithValues();
		String payload = "{\"orderId\":\"A-1\"}";
		when(redisTemplate.opsForValue().get(REDIS_KEY)).thenReturn(payload);
		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		// 其他业务写在同一 key 上的 JSON 对象必须报错清理，不能读成字段全空的令牌
		assertThat(store.get("svc:client")).isNull();
		verifyConditionalCleanup(redisTemplate, payload);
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
		verifyConditionalCleanup(redisTemplate, "not json");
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
	@ExtendWith(OutputCaptureExtension.class)
	void getReturnsNullWithoutDeletingWhenTemplateCannotReadValue(CapturedOutput output) {
		StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
		when(redisTemplate.opsForValue()).thenReturn(valueOperations);
		String token = "synthetic-template-token";
		when(valueOperations.get(REDIS_KEY)).thenThrow(new SerializationException("bad value: " + token));

		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		// 模板层读失败时拿不到原始值做比对，宁可留给 TTL 兜底也不能无条件删除
		assertThat(store.get("svc:client")).isNull();
		assertThat(output.getAll()).contains(REDIS_KEY, "SerializationException", "leaving it to expire")
				.doesNotContain(token);
		verify(redisTemplate, never()).delete(REDIS_KEY);
		verify(redisTemplate, never()).execute(any(RedisScript.class), any(), anyString());
	}

	@Test
	@ExtendWith(OutputCaptureExtension.class)
	void invalidCachedTokenIsConditionallyRemovedWithoutLoggingItsValue(CapturedOutput output) {
		StringRedisTemplate redisTemplate = mockTemplateWithValues();
		String token = "synthetic-cached-token";
		String payload = "{\"accessToken\":\"" + token + "\",\"unknownField\":true}";
		when(redisTemplate.opsForValue().get(REDIS_KEY)).thenReturn(payload);
		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		assertThat(store.get("svc:client")).isNull();
		assertThat(output.getAll()).contains(REDIS_KEY, "UnrecognizedPropertyException", "conditional cleanup")
				.doesNotContain(token);
		verifyConditionalCleanup(redisTemplate, payload);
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
		String expiredJson = "{\"accessToken\":\"t\",\"ttl\":60,\"expireAt\":1}";
		when(redisTemplate.opsForValue().get(REDIS_KEY)).thenReturn(expiredJson);
		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		assertThat(store.get("svc:client")).isNull();
		verifyConditionalCleanup(redisTemplate, expiredJson);
		// 期望值只传 SHA-1 摘要，令牌明文不进 Redis 命令日志
		verify(redisTemplate).execute(any(RedisScript.class), eq(Collections.singletonList(REDIS_KEY)),
				eq("6a19281c0f3b87d82d7f08613fe5ffe4c9841301"));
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

	@Test
	void conditionalRemoveComparesTheExpectedTokenByDigest() {
		StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		store.remove("svc:client", "t");

		// 按值删除走 Lua 比对：期望令牌只以 SHA-1 摘要进入参数，明文不进命令日志
		verify(redisTemplate, never()).delete(REDIS_KEY);
		ArgumentCaptor<RedisScript> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
		verify(redisTemplate).execute(scriptCaptor.capture(), eq(Collections.singletonList(REDIS_KEY)),
				eq("8efd86fb78a56a5145ed7739dcb00c78581c5375"));
		assertThat(scriptCaptor.getValue().getScriptAsString())
				.contains("sha1hex").contains("accessToken").contains("del");
	}

	@Test
	void unconditionalRemoveStillDeletesWithoutComparing() {
		StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
		when(redisTemplate.delete(REDIS_KEY)).thenReturn(Boolean.TRUE);
		RedisTokenStore store = new RedisTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		// 读不到请求实际用的令牌时退化为旧语义：直接删除
		assertThat(store.remove("svc:client")).isTrue();
		verify(redisTemplate).delete(REDIS_KEY);
	}

	private static StringRedisTemplate mockTemplateWithValues() {
		StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
		when(redisTemplate.opsForValue()).thenReturn(valueOperations);
		return redisTemplate;
	}

	/** 断言清理走「比对后删除」脚本，且没有退化成无条件 delete。 */
	private static void verifyConditionalCleanup(StringRedisTemplate redisTemplate, String observedValue) {
		verify(redisTemplate, never()).delete(REDIS_KEY);
		verify(redisTemplate).execute(any(RedisScript.class), eq(Collections.singletonList(REDIS_KEY)),
				eq(sha1Hex(observedValue)));
	}

	private static String sha1Hex(String value) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-1").digest(value.getBytes(StandardCharsets.UTF_8));
			StringBuilder hex = new StringBuilder(digest.length * 2);
			for (byte b : digest) {
				hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
			}
			return hex.toString();
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-1 not available", ex);
		}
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
