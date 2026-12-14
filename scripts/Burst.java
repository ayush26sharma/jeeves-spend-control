import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fires swipes at the API, released together from a start gate, and tallies the answers.
 *
 * Usage: java scripts/Burst.java <baseUrl> <firstCardId> <cardCount> <swipes> <amountMinor>
 * Swipe i goes to card firstCardId + i % cardCount. At most 50 swipes are in flight at once.
 */
public class Burst {

	private static final Pattern DECISION = Pattern.compile("\"decision\":\"(\\w+)\"");

	private static final Pattern REASON = Pattern.compile("\"reason\":\"(\\w+)\"");

	public static void main(String[] args) throws Exception {
		if (args.length != 5) {
			System.err.println("usage: java scripts/Burst.java <baseUrl> <firstCardId> <cardCount> <swipes> <amountMinor>");
			System.exit(2);
		}
		URI endpoint = URI.create(args[0] + "/authorizations");
		long firstCard = Long.parseLong(args[1]);
		int cardCount = Integer.parseInt(args[2]);
		int swipes = Integer.parseInt(args[3]);
		long amountMinor = Long.parseLong(args[4]);

		HttpClient http = HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(Duration.ofSeconds(5))
			.build();
		Map<String, AtomicLong> tally = new ConcurrentHashMap<>();
		CountDownLatch startGate = new CountDownLatch(1);
		long started;
		try (ExecutorService pool = Executors.newFixedThreadPool(Math.min(swipes, 50))) {
			for (int i = 0; i < swipes; i++) {
				long card = firstCard + i % cardCount;
				pool.submit(() -> {
					startGate.await();
					String body = """
							{"networkAuthId":"%s","cardId":%d,"amountMinor":%d,"merchantName":"Demo Merchant","mcc":"5734"}"""
						.formatted(UUID.randomUUID(), card, amountMinor);
					String outcome;
					try {
						HttpResponse<String> response = http.send(HttpRequest.newBuilder(endpoint)
							.timeout(Duration.ofSeconds(5)) // a hung app shows up as errors, not a frozen demo
							.header("Content-Type", "application/json")
							.POST(HttpRequest.BodyPublishers.ofString(body))
							.build(), HttpResponse.BodyHandlers.ofString());
						outcome = outcome(response);
					}
					catch (Exception ex) {
						outcome = "ERROR " + ex.getClass().getSimpleName();
					}
					tally.computeIfAbsent(outcome, k -> new AtomicLong()).incrementAndGet();
					return null;
				});
			}
			started = System.nanoTime();
			startGate.countDown();
		} // close() waits for every swipe to finish
		long elapsedMs = Math.max((System.nanoTime() - started) / 1_000_000, 1);

		new TreeMap<>(tally).forEach((outcome, count) -> System.out.printf("  %-26s %d%n", outcome, count.get()));
		System.out.printf("  %d swipes in %d ms (%.0f swipes/s)%n", swipes, elapsedMs, swipes * 1000.0 / elapsedMs);
	}

	private static String outcome(HttpResponse<String> response) {
		if (response.statusCode() != 200) {
			return "HTTP " + response.statusCode();
		}
		Matcher decision = DECISION.matcher(response.body());
		Matcher reason = REASON.matcher(response.body());
		String result = decision.find() ? decision.group(1) : "?";
		return reason.find() ? result + " " + reason.group(1) : result;
	}

}
