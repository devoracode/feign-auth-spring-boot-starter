package io.github.devoracode.feignauth.oauth2;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;
import lombok.ToString;

import java.io.Serializable;

/**
 * 带绝对过期时间戳的已缓存 OAuth2 访问令牌。
 *
 * @author devoracode
 * @since 1.0.0
 */
@Data
// 令牌值不得进入 toString，防止日志/异常拼接泄露
@ToString(exclude = "accessToken")
public class OAuth2AccessToken implements Serializable {

	private static final long serialVersionUID = 1L;

	/** 访问令牌，不应记入日志。例：{@code token.setAccessToken(value); token.getAccessToken();}。 */
	private String accessToken;

	/** 写入缓存时使用的有效秒数。例：{@code token.setTtl(300); token.getTtl();}。 */
	private long ttl;

	/** 本地缓存认定令牌过期的绝对时间（毫秒）。例：{@code token.setExpireAt(refreshAt); token.getExpireAt();}。 */
	private long expireAt;

	/**
	 * 按本机时间判断缓存是否到达刷新点；此派生值不写入 Redis JSON。
	 * <p>例：{@code boolean needsRefresh = token.isExpired()}。
	 * @return 当前时间达到或超过缓存过期时间时返回 {@code true}
	 */
	@JsonIgnore
	public boolean isExpired() {
		return System.currentTimeMillis() >= this.expireAt;
	}

}
