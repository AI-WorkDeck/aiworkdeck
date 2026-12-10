// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba;

import com.checkba.config.RepositoryWarmup;
import com.checkba.service.ai.tools.WebTools;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.Repository;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * S2b (dev-board#2075): desktop repositories bootstrap lazily and RepositoryWarmup initializes the rest after ready.
 * A request may reach a repository the warm-up has not reached yet: it must initialize on demand, return a real
 * result, and end up with the same singleton the warm-up sees. The automatic warm-up is off here so the
 * repositories are provably cold when the race starts.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:warmup-race;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.license.dir=${java.io.tmpdir}/awd-warmup-race-license",
        "awd.repository-warmup.enabled=false"
})
@ActiveProfiles("desktop")
class DesktopRepositoryWarmupRaceTest {

    @AfterAll
    static void resetLocalIdentityStatic() {
        com.checkba.controller.AuthController.registerLocalIdentityService(null);
    }

    @MockBean
    private WebTools webTools;

    @Autowired
    private ConfigurableApplicationContext context;

    @Test
    void requestsOnColdRepositoriesRaceTheWarmupSafely() throws Exception {
        assertEquals(0, context.getBeanNamesForType(RepositoryWarmup.class).length, "automatic warm-up must be off here");
        var beans = context.getBeanFactory();
        List<String> cold = Arrays.stream(context.getBeanNamesForType(Repository.class, true, true))
                .filter(name -> !beans.containsSingleton(name)).toList();
        assertTrue(cold.size() > 100, "expected most repositories cold under LAZY, got " + cold.size());

        int requesters = 7;
        ExecutorService pool = Executors.newFixedThreadPool(requesters + 1);
        CountDownLatch go = new CountDownLatch(1);
        Map<String, Object> seenByRequests = new ConcurrentHashMap<>();
        List<Future<?>> requests = new ArrayList<>();
        try {
            Future<List<String>> warmup = pool.submit(() -> { go.await(); return RepositoryWarmup.warmAll(context); });
            // Requests walk the cold list from the other end, so they collide with the warm-up in the middle.
            List<String> reversed = new ArrayList<>(cold);
            Collections.reverse(reversed);
            for (int t = 0; t < requesters; t++) {
                int offset = t;
                requests.add(pool.submit(() -> {
                    go.await();
                    for (int i = offset; i < reversed.size(); i += 2) { // overlapping stripes: threads also collide with each other
                        String name = reversed.get(i);
                        Object repository = context.getBean(name);
                        if (repository instanceof CrudRepository<?, ?> crud) assertTrue(crud.count() >= 0);
                        Object previous = seenByRequests.putIfAbsent(name, repository);
                        if (previous != null) assertSame(previous, repository, name);
                    }
                    return null;
                }));
            }
            go.countDown();
            assertEquals(List.of(), warmup.get(60, TimeUnit.SECONDS));
            for (Future<?> request : requests) request.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        for (String name : cold) {
            assertTrue(beans.containsSingleton(name), name + " initialized");
            if (seenByRequests.containsKey(name)) assertSame(seenByRequests.get(name), context.getBean(name), name);
        }
    }
}
