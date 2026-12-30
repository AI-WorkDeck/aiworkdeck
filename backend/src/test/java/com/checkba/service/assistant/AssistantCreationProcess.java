// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserAssistantRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectService;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/** Child JVM for AssistantAreaPostgresTest. No application boot, web server, scheduler or external service. */
public final class AssistantCreationProcess {
    private AssistantCreationProcess() {}

    public static void main(String[] args) throws Exception {
        String url = args[0];
        // This helper only uses the parent's newly created, trust-authenticated local test cluster.
        if (!url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/awd")) {
            throw new IllegalArgumentException("Expected the disposable loopback test cluster");
        }
        Long userId = Long.valueOf(args[1]);
        Path result = Path.of(args[2]);
        var factory = new LocalContainerEntityManagerFactoryBean();
        factory.setDataSource(new DriverManagerDataSource(url, "awd", ""));
        factory.setPackagesToScan("com.checkba.model.entity");
        factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        factory.setJpaPropertyMap(Map.of(
                "hibernate.hbm2ddl.auto", "none",
                "hibernate.physical_naming_strategy", "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy"));
        factory.afterPropertiesSet();
        try {
            var emf = Objects.requireNonNull(factory.getObject());
            var tx = new JpaTransactionManager(emf);
            var repositories = new JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(emf));
            var users = repositories.getRepository(UserRepository.class);
            var realRows = repositories.getRepository(UserAssistantRepository.class);
            var firstRead = new AtomicBoolean(true);
            var rows = (UserAssistantRepository) Proxy.newProxyInstance(UserAssistantRepository.class.getClassLoader(),
                    new Class<?>[]{UserAssistantRepository.class}, (proxy, method, arguments) -> {
                        Object value;
                        try {
                            value = method.invoke(realRows, arguments);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                        if (method.getName().equals("findFirstByUserIdAndIsDefaultTrueAndDeletedFalseOrderByIdAsc")
                                && firstRead.getAndSet(false)) {
                            if (((Optional<?>) value).isPresent()) {
                                throw new IllegalStateException("Parent released the lock before both first visits");
                            }
                            System.out.println("ASSISTANT_PROCESS_READY");
                            System.out.flush();
                            // Continue only after the other JVM has read the empty database too.
                            if (System.in.read() < 0) throw new IllegalStateException("Parent stopped before both first visits");
                        }
                        return value;
                    });
            var projects = repositories.getRepository(ProjectRepository.class);
            var members = repositories.getRepository(ProjectMemberRepository.class);
            var assignments = repositories.getRepository(AssistantAssignmentRepository.class);
            var projectService = new ProjectService(projects, members, users, null, null, null, null, null,
                    null, null, null, null, null, event -> {});
            var service = new AssistantService(rows, null, null, assignments, null, projects, users,
                    projectService, null, null, tx);
            Long id = new TransactionTemplate(tx).execute(status -> service.ensureDefault(userId).getId());
            Files.writeString(result, Objects.requireNonNull(id).toString());
        } finally {
            factory.destroy();
        }
    }
}
