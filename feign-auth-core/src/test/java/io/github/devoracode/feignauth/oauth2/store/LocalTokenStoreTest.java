package io.github.devoracode.feignauth.oauth2.store;

import io.github.devoracode.feignauth.oauth2.OAuth2AccessToken;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link LocalTokenStore} 的测试：过期令牌惰性剔除、覆盖写入与 remove 的返回值语义。
 */
class LocalTokenStoreTest {

	private final LocalTokenStore store = new LocalTokenStore();

	@Test
	void unknownKeyReadsAsNull() {
		assertThat(store.get("measure:telemetry")).isNull();
	}

	@Test
	void tokenValidInTheFutureIsReturned() {
		OAuth2AccessToken token = token("token-live", System.currentTimeMillis() + 60_000L);
		store.put("measure:telemetry", token);

		assertThat(store.get("measure:telemetry")).isSameAs(token);
	}

	@Test
	void expiredTokenIsNotReturnedAndIsEvictedFromTheCache() {
		store.put("measure:telemetry", token("token-dead", System.currentTimeMillis() - 1L));

		assertThat(store.get("measure:telemetry")).isNull();
		// 只有真的从 Map 里摘掉才算剔除：否则同一 key 会永远停在「读不到但占着内存」的状态
		assertThat(store.remove("measure:telemetry")).isFalse();
	}

	@Test
	void expiryIsEvaluatedOnReadSoRotatedTokenReplacesTheDeadOne() {
		store.put("measure:telemetry", token("token-dead", System.currentTimeMillis() - 1L));
		OAuth2AccessToken refreshed = token("token-refreshed", System.currentTimeMillis() + 60_000L);

		store.put("measure:telemetry", refreshed);

		// 覆盖写入用的还是同一个 key，读到的必须是新令牌
		assertThat(store.get("measure:telemetry")).isSameAs(refreshed);
	}

	@Test
	void removeReportsWhetherAnEntryWasPresent() {
		store.put("measure:telemetry", token("token-1", System.currentTimeMillis() + 60_000L));

		assertThat(store.remove("measure:telemetry")).isTrue();
		// 驱逐冷却与重试判定依赖这个返回值，第二次必须报 false
		assertThat(store.remove("measure:telemetry")).isFalse();
	}

	@Test
	void keysAreIndependentPerClient() {
		store.put("measure:telemetry", token("token-telemetry", System.currentTimeMillis() + 60_000L));
		store.put("measure:event", token("token-event", System.currentTimeMillis() + 60_000L));

		assertThat(store.get("measure:telemetry").getAccessToken()).isEqualTo("token-telemetry");
		assertThat(store.remove("measure:telemetry")).isTrue();
		assertThat(store.get("measure:event").getAccessToken()).isEqualTo("token-event");
	}

	@Test
	void concurrentRefreshDuringExpiryCheckSurvivesTheCleanup() {
		OAuth2AccessToken stale = mock(OAuth2AccessToken.class);
		store.put("measure:telemetry", stale);
		OAuth2AccessToken refreshed = token("token-refreshed", System.currentTimeMillis() + 60_000L);
		// 确定性复现 W2 窗口：isExpired() 求值期间另一线程完成刷新写入，
		// 随后的清理只能摘掉读到的旧条目，不能无条件 remove(key) 误删新令牌
		when(stale.isExpired()).thenAnswer(invocation -> {
			store.put("measure:telemetry", refreshed);
			return true;
		});

		assertThat(store.get("measure:telemetry")).isNull();
		assertThat(store.get("measure:telemetry")).isSameAs(refreshed);
	}

	@Test
	void conditionalRemoveDeletesOnlyTheMatchingToken() {
		OAuth2AccessToken used = token("token-used", System.currentTimeMillis() + 60_000L);
		store.put("measure:telemetry", used);

		// 迟到的 401 携带的是旧令牌，缓存里已是新令牌：按值删除必须落空，新令牌保留
		assertThat(store.remove("measure:telemetry", "token-rotated")).isFalse();
		assertThat(store.get("measure:telemetry")).isSameAs(used);

		assertThat(store.remove("measure:telemetry", "token-used")).isTrue();
		assertThat(store.get("measure:telemetry")).isNull();
	}

	@Test
	void defaultConditionalRemoveKeepsLegacySemanticsForCustomStores() {
		// 只实现三个旧方法的自建 store 不重写新默认方法：必须退化为无条件 remove，行为不变
		OAuth2AccessToken[] holder = new OAuth2AccessToken[1];
		TokenStore legacy = new TokenStore() {
			@Override
			public OAuth2AccessToken get(String key) {
				return holder[0];
			}

			@Override
			public void put(String key, OAuth2AccessToken token) {
				holder[0] = token;
			}

			@Override
			public boolean remove(String key) {
				boolean present = holder[0] != null;
				holder[0] = null;
				return present;
			}
		};
		legacy.put("k", token("t", System.currentTimeMillis() + 60_000L));

		assertThat(legacy.remove("k", "some-other-token")).isTrue();
		assertThat(legacy.get("k")).isNull();
	}

	private static OAuth2AccessToken token(String accessToken, long expireAt) {
		OAuth2AccessToken token = new OAuth2AccessToken();
		token.setAccessToken(accessToken);
		token.setExpireAt(expireAt);
		return token;
	}

}
