package io.github.devoracode.feignauth.compat.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 进程内的 IdP + 业务 API 模拟平台：一个 HttpServer 承载本模块全部场景的端点和调用记录。
 *
 * <p>令牌按服务维护一个「代」：{@link #revokeOrderToken()} 之后旧令牌立即失效，
 * 取号端点下发下一代令牌，用于验证过期驱逐与重放。所有计数器与记录在 {@link #reset()} 后清零。
 *
 * @author devoracode
 */
public final class MockPlatform {

	private static final HttpServer SERVER = start();

	private static final String ORIGIN = "http://127.0.0.1:" + SERVER.getAddress().getPort();

	private static final AtomicInteger ORDER_GENERATION = new AtomicInteger();

	private static final AtomicInteger BIZ_GENERATION = new AtomicInteger();

	private static final AtomicInteger COOLDOWN_GENERATION = new AtomicInteger();

	private static final AtomicBoolean REVOKE_COOLDOWN_AFTER_FETCH = new AtomicBoolean();

	private static final AtomicInteger WRITE_GENERATION = new AtomicInteger();

	private static final Map<String, AtomicInteger> TOKEN_CALLS = new ConcurrentHashMap<>();

	private static final Map<String, AtomicInteger> BUSINESS_CALLS = new ConcurrentHashMap<>();

	private static final Map<String, List<Captured>> TOKEN_REQUESTS = new ConcurrentHashMap<>();

	private static final Map<String, List<Captured>> BUSINESS_REQUESTS = new ConcurrentHashMap<>();

	private MockPlatform() {
	}

	public static String origin() {
		return ORIGIN;
	}

	public static void reset() {
		ORDER_GENERATION.set(0);
		BIZ_GENERATION.set(0);
		COOLDOWN_GENERATION.set(0);
		REVOKE_COOLDOWN_AFTER_FETCH.set(false);
		WRITE_GENERATION.set(0);
		TOKEN_CALLS.clear();
		BUSINESS_CALLS.clear();
		TOKEN_REQUESTS.clear();
		BUSINESS_REQUESTS.clear();
	}

	public static int tokenCalls(String service) {
		AtomicInteger counter = TOKEN_CALLS.get(service);
		return counter == null ? 0 : counter.get();
	}

	public static int businessCalls(String service) {
		AtomicInteger counter = BUSINESS_CALLS.get(service);
		return counter == null ? 0 : counter.get();
	}

	public static List<Captured> tokenRequests(String service) {
		return TOKEN_REQUESTS.getOrDefault(service, Collections.<Captured>emptyList());
	}

	public static List<Captured> businessRequests(String service) {
		return BUSINESS_REQUESTS.getOrDefault(service, Collections.<Captured>emptyList());
	}

	public static String orderToken() {
		return "order-token-" + ORDER_GENERATION.get();
	}

	public static String bizToken() {
		return "biz-token-" + BIZ_GENERATION.get();
	}

	public static String cooldownToken() {
		return "cooldown-token-" + COOLDOWN_GENERATION.get();
	}

	public static String writeToken() {
		return "write-token-" + WRITE_GENERATION.get();
	}

	public static void revokeOrderToken() {
		ORDER_GENERATION.incrementAndGet();
	}

	public static void revokeBizToken() {
		BIZ_GENERATION.incrementAndGet();
	}

	public static void revokeCooldownToken() {
		COOLDOWN_GENERATION.incrementAndGet();
	}

	public static void revokeWriteToken() {
		WRITE_GENERATION.incrementAndGet();
	}

	/** 下一次取号返回当前代令牌后立即轮换：模拟令牌在取到之后、使用之前失效。 */
	public static void revokeCooldownAfterNextFetch() {
		REVOKE_COOLDOWN_AFTER_FETCH.set(true);
	}

	private static HttpServer start() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			ExecutorService executor = Executors.newCachedThreadPool(task -> {
				Thread thread = new Thread(task, "feign-auth-mock");
				thread.setDaemon(true);
				return thread;
			});
			server.setExecutor(executor);
			server.createContext("/", MockPlatform::handle);
			server.start();
			return server;
		}
		catch (IOException ex) {
			throw new IllegalStateException("Cannot start mock platform", ex);
		}
	}

	private static void handle(HttpExchange exchange) throws IOException {
		String path = exchange.getRequestURI().getPath();
		String body = readBody(exchange);
		try {
			if (path.startsWith("/oauth/")) {
				handleToken(exchange, path, body);
				return;
			}
			if (path.startsWith("/order/")) {
				handleOrder(exchange, path, body);
				return;
			}
			if (path.startsWith("/catalog/")) {
				handleCatalog(exchange, path, body);
				return;
			}
			if (path.startsWith("/legacy/")) {
				handleConstantToken(exchange, "legacy", "legacy-token", body);
				return;
			}
			if (path.startsWith("/nested/")) {
				handleConstantToken(exchange, "nested", "nested-token", body);
				return;
			}
			if (path.startsWith("/slow/")) {
				handleConstantToken(exchange, "slow", "slow-token", body);
				return;
			}
			if (path.startsWith("/biz/")) {
				handleBiz(exchange, body);
				return;
			}
			if (path.startsWith("/cooldown/")) {
				handleConstantToken(exchange, "cooldown", cooldownToken(), body);
				return;
			}
			if (path.startsWith("/write/")) {
				handleConstantToken(exchange, "write", writeToken(), body);
				return;
			}
			if (path.startsWith("/console/auth-orders/")) {
				handleConsole(exchange, path, body);
				return;
			}
			if (path.startsWith("/partner/public/")) {
				recordBusiness("partner-public", exchange, body);
				respond(exchange, "sk-public".equals(header(exchange, "X-Api-Key")) ? 200 : 401,
						"sk-public".equals(header(exchange, "X-Api-Key")) ? "ok" : "bad api key");
				return;
			}
			if (path.startsWith("/partner/client/")) {
				handleConstantToken(exchange, "partner-api", "partner-token", body);
				return;
			}
			if (path.startsWith("/unmatched/")) {
				recordBusiness("unmatched", exchange, body);
				respond(exchange, 200, "public");
				return;
			}
			respond(exchange, 404, "no mock route");
		}
		finally {
			exchange.close();
		}
	}

	private static void handleToken(HttpExchange exchange, String path, String body) throws IOException {
		if ("/oauth/order".equals(path)) {
			recordToken("order", exchange, body);
			respondJson(exchange, "{\"access_token\":\"" + orderToken() + "\",\"expires_in\":600}");
		}
		else if ("/oauth/catalog".equals(path)) {
			recordToken("catalog", exchange, body);
			String appId = formValue(body, "appId");
			respondJson(exchange, "{\"access_token\":\"catalog-" + appId + "\",\"expires_in\":600}");
		}
		else if ("/oauth/legacy".equals(path)) {
			recordToken("legacy", exchange, body);
			respondJson(exchange, "{\"access_token\":\"legacy-token\",\"expires_in\":600}");
		}
		else if ("/oauth/nested".equals(path)) {
			recordToken("nested", exchange, body);
			respondJson(exchange, "{\"code\":0,\"data\":{\"accessToken\":\"nested-token\",\"expires\":7200}}");
		}
		else if ("/oauth/biz".equals(path)) {
			recordToken("biz", exchange, body);
			respondJson(exchange, "{\"access_token\":\"" + bizToken() + "\",\"expires_in\":600}");
		}
		else if ("/oauth/slow".equals(path)) {
			recordToken("slow", exchange, body);
			sleep(150);
			respondJson(exchange, "{\"access_token\":\"slow-token\",\"expires_in\":600}");
		}
		else if ("/oauth/cooldown".equals(path)) {
			recordToken("cooldown", exchange, body);
			String issued = cooldownToken();
			if (REVOKE_COOLDOWN_AFTER_FETCH.compareAndSet(true, false)) {
				COOLDOWN_GENERATION.incrementAndGet();
			}
			respondJson(exchange, "{\"access_token\":\"" + issued + "\",\"expires_in\":600}");
		}
		else if ("/oauth/write".equals(path)) {
			recordToken("write", exchange, body);
			respondJson(exchange, "{\"access_token\":\"" + writeToken() + "\",\"expires_in\":600}");
		}
		else if ("/oauth/partner".equals(path)) {
			recordToken("partner-api", exchange, body);
			respondJson(exchange, "{\"access_token\":\"partner-token\",\"expires_in\":600}");
		}
		else {
			respond(exchange, 404, "no such token endpoint");
		}
	}

	private static void handleOrder(HttpExchange exchange, String path, String body) throws IOException {
		recordBusiness("order", exchange, body);
		if (path.endsWith("/not-found")) {
			respond(exchange, 404, "missing");
			return;
		}
		if (path.endsWith("/server-error")) {
			respond(exchange, 500, "boom");
			return;
		}
		boolean accepted = ("Bearer " + orderToken()).equals(header(exchange, "Authorization"));
		respond(exchange, accepted ? 200 : 401, accepted ? "ok" : "expired token");
	}

	private static void handleCatalog(HttpExchange exchange, String path, String body) throws IOException {
		recordBusiness("catalog", exchange, body);
		String expected = path.contains("/event/") ? "catalog-event"
				: path.contains("/telemetry/") ? "catalog-telemetry" : "catalog-default";
		boolean accepted = expected.equals(header(exchange, "x-token"));
		respond(exchange, accepted ? 200 : 401, accepted ? "ok" : "unknown client token");
	}

	private static void handleConstantToken(HttpExchange exchange, String service, String token, String body)
			throws IOException {
		recordBusiness(service, exchange, body);
		boolean accepted = token.equals(header(exchange, "x-token"));
		respond(exchange, accepted ? 200 : 401, accepted ? "ok" : "expired token");
	}

	private static void handleBiz(HttpExchange exchange, String body) throws IOException {
		recordBusiness("biz", exchange, body);
		if (bizToken().equals(header(exchange, "x-token"))) {
			respond(exchange, 200, "ok");
			return;
		}
		respond(exchange, 400, "{\"code\":10001,\"msg\":\"token expired\"}");
	}

	private static void handleConsole(HttpExchange exchange, String path, String body) throws IOException {
		recordBusiness("console", exchange, body);
		// 只有 console-orders 配了 token-prefix，兜底服务直接发原始值
		String expected = path.contains("/orders/") ? "Key sk-orders" : "sk-default";
		boolean accepted = expected.equals(header(exchange, "X-Api-Key"));
		respond(exchange, accepted ? 200 : 401, accepted ? "ok" : "bad api key");
	}

	private static void recordToken(String service, HttpExchange exchange, String body) {
		TOKEN_CALLS.computeIfAbsent(service, key -> new AtomicInteger()).incrementAndGet();
		TOKEN_REQUESTS.computeIfAbsent(service, key -> new CopyOnWriteArrayList<>())
				.add(Captured.from(exchange, body));
	}

	private static void recordBusiness(String service, HttpExchange exchange, String body) {
		BUSINESS_CALLS.computeIfAbsent(service, key -> new AtomicInteger()).incrementAndGet();
		BUSINESS_REQUESTS.computeIfAbsent(service, key -> new CopyOnWriteArrayList<>())
				.add(Captured.from(exchange, body));
	}

	private static String header(HttpExchange exchange, String name) {
		return exchange.getRequestHeaders().getFirst(name);
	}

	private static String formValue(String body, String name) {
		if (body == null || body.isEmpty()) {
			return "";
		}
		for (String pair : body.split("&")) {
			int index = pair.indexOf('=');
			String key = index < 0 ? pair : pair.substring(0, index);
			if (name.equals(decode(key))) {
				return index < 0 ? "" : decode(pair.substring(index + 1));
			}
		}
		return "";
	}

	private static String decode(String value) {
		try {
			return URLDecoder.decode(value, "UTF-8");
		}
		catch (UnsupportedEncodingException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static String readBody(HttpExchange exchange) throws IOException {
		InputStream in = exchange.getRequestBody();
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		byte[] chunk = new byte[4096];
		int read;
		while ((read = in.read(chunk)) != -1) {
			buffer.write(chunk, 0, read);
		}
		return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
	}

	private static void respond(HttpExchange exchange, int status, String body) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.sendResponseHeaders(status, bytes.length);
		try (OutputStream out = exchange.getResponseBody()) {
			out.write(bytes);
		}
	}

	private static void respondJson(HttpExchange exchange, String body) throws IOException {
		exchange.getResponseHeaders().set("Content-Type", "application/json");
		respond(exchange, 200, body);
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	/** 一次被调用的请求快照。 */
	public static final class Captured {

		private final String method;

		private final String path;

		private final String query;

		private final Map<String, String> headers;

		private final String body;

		private Captured(String method, String path, String query, Map<String, String> headers, String body) {
			this.method = method;
			this.path = path;
			this.query = query;
			this.headers = headers;
			this.body = body;
		}

		private static Captured from(HttpExchange exchange, String body) {
			Map<String, String> headers = new LinkedHashMap<>();
			exchange.getRequestHeaders().forEach((name, values) -> {
				if (values != null && !values.isEmpty()) {
					headers.put(name, values.get(0));
				}
			});
			return new Captured(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
					exchange.getRequestURI().getRawQuery(), headers, body);
		}

		public String method() {
			return this.method;
		}

		public String path() {
			return this.path;
		}

		public String query() {
			return this.query == null ? "" : this.query;
		}

		public String body() {
			return this.body == null ? "" : this.body;
		}

		public String header(String name) {
			for (Map.Entry<String, String> entry : this.headers.entrySet()) {
				if (entry.getKey().equalsIgnoreCase(name)) {
					return entry.getValue();
				}
			}
			return null;
		}

		public boolean hasHeader(String name) {
			return header(name) != null;
		}

		@Override
		public String toString() {
			return this.method + " " + this.path + " " + this.headers;
		}

	}

}
