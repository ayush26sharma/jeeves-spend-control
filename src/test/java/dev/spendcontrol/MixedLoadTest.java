package dev.spendcontrol;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import dev.spendcontrol.authorization.AuthorizationService;
import dev.spendcontrol.authorization.SwipeRequest;
import dev.spendcontrol.budget.TeamRepository;
import dev.spendcontrol.budget.TeamRepository.TeamView;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.web.server.ResponseStatusException;

/**
 * Spec test 7: new swipes, duplicate retries and reversals run in parallel while a reader polls the team.
 * Every snapshot must satisfy budget − available = held. Swipes must never throw. A reversal may get 404 or 409, or
 * lose a deadlock to its own retry; anything else fails the test.
 */
class MixedLoadTest extends IntegrationTest {

	private static final int OPERATIONS = 300;

	@Autowired
	AuthorizationService service;

	@Autowired
	TeamRepository teams;

	@Test
	void budgetMinusAvailableAlwaysEqualsHeld() throws Exception {
		long team = data.team(1_000_000);
		List<Long> cards = data.cards(team, 100);
		Random random = new Random(42);
		int[] kinds = random.ints(OPERATIONS, 0, 4).toArray(); // 0 or 1: new swipe, 2: duplicate, 3: reversal
		long[] amounts = random.longs(OPERATIONS, 10_000, 200_001).toArray(); // ₹100 to ₹2,000

		List<SwipeRequest> issued = new CopyOnWriteArrayList<>();
		AtomicInteger newSwipes = new AtomicInteger();
		AtomicInteger reversed = new AtomicInteger();
		List<TeamView> badSnapshots = new CopyOnWriteArrayList<>();
		AtomicInteger polls = new AtomicInteger();
		AtomicBoolean running = new AtomicBoolean(true);

		Thread poller = Thread.ofPlatform().start(() -> {
			while (running.get()) {
				TeamView view = teams.view(team).orElseThrow();
				polls.incrementAndGet();
				if (!balanced(view)) {
					badSnapshots.add(view);
				}
			}
		});

		List<Future<?>> operations = new ArrayList<>();
		try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
			for (int i = 0; i < OPERATIONS; i++) {
				int op = i;
				operations.add(pool.submit(() -> {
					if (kinds[op] <= 1 || issued.isEmpty()) {
						// The k-th new swipe goes to card k % 100: at most two per card.
						SwipeRequest swipe = TestData.swipe(cards.get(newSwipes.getAndIncrement() % cards.size()),
								amounts[op]);
						issued.add(swipe);
						service.authorize(swipe); // never throws for a valid swipe
					}
					else {
						SwipeRequest earlier = issued.get(ThreadLocalRandom.current().nextInt(issued.size()));
						if (kinds[op] == 2) {
							service.authorize(earlier); // a retry with the same details: never a 409
						}
						else {
							try {
								service.reverse(earlier.networkAuthId());
								reversed.incrementAndGet();
							}
							catch (ResponseStatusException | TransientDataAccessException expected) {
								// 404 (not stored yet), 409 (declined), or losing a deadlock to its own retry
							}
						}
					}
				}));
			}
		}
		running.set(false);
		poller.join();
		for (Future<?> operation : operations) {
			operation.get(); // any other exception fails the test
		}

		assertThat(badSnapshots).isEmpty();
		assertThat(polls.get()).isPositive();
		assertThat(reversed.get()).isPositive();
		TeamView end = teams.view(team).orElseThrow();
		assertThat(balanced(end)).isTrue();
		assertThat(end.heldMinor()).isPositive().isEqualTo(data.approvedTotal(team));
	}

	private static boolean balanced(TeamView view) {
		return view.budgetMinor() - view.availableMinor() == view.heldMinor() && view.availableMinor() >= 0;
	}

}
