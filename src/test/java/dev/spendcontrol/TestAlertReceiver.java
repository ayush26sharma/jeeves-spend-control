package dev.spendcontrol;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;

/**
 * The alert webhook for tests: a JDK HttpServer on a free port, started once per JVM. Like a real receiver it
 * processes each Idempotency-Key once and drops repeats. While "down" it answers 503.
 */
final class TestAlertReceiver {

	private static final Map<String, AtomicInteger> received = new ConcurrentHashMap<>();

	private static final Map<String, AtomicInteger> processed = new ConcurrentHashMap<>();

	private static final Map<String, String> bodies = new ConcurrentHashMap<>();

	private static volatile boolean down;

	private static final HttpServer server = start();

	private TestAlertReceiver() {
	}

	static String url() {
		return "http://localhost:" + server.getAddress().getPort() + "/alerts";
	}

	static void setDown(boolean isDown) {
		down = isDown;
	}

	/** Posts that arrived with this Idempotency-Key while the receiver was up. */
	static int received(String key) {
		return received.getOrDefault(key, new AtomicInteger()).get();
	}

	/** Times this key was processed: at most once, however often it arrives. */
	static int processed(String key) {
		return processed.getOrDefault(key, new AtomicInteger()).get();
	}

	/** The JSON body of the post that was processed for this key. */
	static String body(String key) {
		return bodies.get(key);
	}

	private static HttpServer start() {
		try {
			HttpServer httpServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
			httpServer.createContext("/alerts", exchange -> {
				String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
				int status = 503;
				if (!down) {
					String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
					if (received.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet() == 1) {
						processed.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
						bodies.put(key, body);
					}
					status = 200;
				}
				exchange.sendResponseHeaders(status, -1);
				exchange.close();
			});
			httpServer.setExecutor(Executors.newCachedThreadPool(runnable -> {
				Thread thread = new Thread(runnable, "test-alert-receiver");
				thread.setDaemon(true);
				return thread;
			}));
			httpServer.start();
			return httpServer;
		}
		catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
	}

}
