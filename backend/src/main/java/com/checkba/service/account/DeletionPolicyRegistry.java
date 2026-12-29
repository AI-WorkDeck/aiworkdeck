// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.lang.reflect.Modifier;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;

/** Explicit inventory, not SQL and not authorization to delete. No catch-all policy. */
public final class DeletionPolicyRegistry {
    public record Policy(String table, String entity, List<String> identityFields, List<String> parentFields,
                         String personalAction, String sharedAction, String personalRule, String sharedRule,
                         String basis, String reviewDate) {}
    /**
     * Names a person, device or account, or opens access for one. Deliberately broad: a false hit only costs one inventory line.
     * Token counts (tokensIn, tokenCount, tokenUsageId) are amounts, not credentials.
     */
    private static final Pattern IDENTITY = Pattern.compile(
            "(user|owner|account|author|actor|recipient|sender|assignee|applicant|lawyer|partner|creator|reviewer|member"
                    + "|contact|phone|email|avatar|displayName|timekeeper|handler|leadId|committee|targetId|scopeKey"
                    + "|conversationScope|convKey|clientName|buyer|payer|repoKey"
                    + "|install(ation)?Id|desktopId|device|mobile|realName|nickName|fullName|firstName|lastName|participant|speaker"
                    + "|sourceName|partyName|parties|idCard|idNumber|passport|openId|unionId|weChat|birth|gender|address"
                    + "|(source|client|remote|login|last)Ip$|^ip$"
                    + "|token(?!s|Usage|Count)|secret|passcode|password|keyEnc|accessCode|By(Id|Name|UserId)?$)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PARENT = Pattern.compile(".+(Id|Uid|Key|Scope)$");
    /** SPLIT: part of the table is accounting (some columns, or only billed rows); the rule text says which part stays. */
    private static final Set<String> ACCOUNTING = Set.of("RESTRICT_ACCOUNTING", "SPLIT_CONTENT_AND_ACCOUNTING");
    /**
     * REVOKE_PERSONAL_ACCESS: end only the closing person's own link, invitation, membership or appointment; others keep theirs.
     * SPLIT_ORDINARY_AND_SAFETY: ordinary feedback loses its personal data at closure, system review cases keep their own retention.
     */
    private static final Set<String> ACTIONS = Set.of("DELETE_PERSONAL", "REVIEW_CONTENT", "EXISTING_RETENTION",
            "EXECUTION_RECORD", "RESTRICT_ACCOUNTING", "SPLIT_CONTENT_AND_ACCOUNTING",
            "REVOKE_PERSONAL_ACCESS", "SPLIT_ORDINARY_AND_SAFETY");
    private final List<Policy> policies;

    public DeletionPolicyRegistry(List<Policy> policies) {
        var tables = new HashSet<String>();
        for (var policy : policies) {
            if (policy.table() == null || !tables.add(policy.table()) || policy.entity() == null
                    || policy.identityFields() == null || policy.parentFields() == null
                    || blank(policy.personalAction()) || !ACTIONS.contains(policy.personalAction())
                    || blank(policy.sharedAction()) || !ACTIONS.contains(policy.sharedAction()) || blank(policy.basis())
                    || blank(policy.personalRule()) || blank(policy.sharedRule())
                    || (blank(policy.reviewDate()) && (ACCOUNTING.contains(policy.personalAction())
                            || ACCOUNTING.contains(policy.sharedAction()))))
                throw new IllegalStateException("Invalid deletion inventory entry");
            if (!blank(policy.reviewDate())) requireDate(policy);
            if (repeats(policy.identityFields()) || repeats(policy.parentFields()))
                throw new IllegalStateException("Field listed twice: " + policy.table());
        }
        this.policies = List.copyOf(policies);
    }
    private static void requireDate(Policy policy) {
        try { LocalDate.parse(policy.reviewDate()); }
        catch (DateTimeParseException e) {
            throw new IllegalStateException("Invalid review date: " + policy.table() + " " + policy.reviewDate(), e);
        }
    }
    private static boolean repeats(List<String> fields) { return new HashSet<>(fields).size() != fields.size(); }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
    public List<Policy> policies() { return policies; }

    public static DeletionPolicyRegistry load() {
        try (var input = DeletionPolicyRegistry.class.getResourceAsStream("/account-deletion-policies.json")) {
            if (input == null) throw new IllegalStateException("Missing deletion inventory");
            return new DeletionPolicyRegistry(new ObjectMapper().readValue(input, new TypeReference<List<Policy>>() {}));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Invalid deletion inventory", e);
        }
    }

    /** CI supplies the complete entity set; also detects new identity columns and parent links on an existing entity. */
    public void validate(Set<Class<?>> entities) {
        var byTable = new HashMap<String, Policy>();
        policies.forEach(p -> byTable.put(p.table(), p));
        for (var type : entities) {
            var annotation = type.getAnnotation(Table.class);
            if (annotation == null) throw new IllegalStateException("Entity has no explicit table: " + type.getName());
            var policy = byTable.remove(annotation.name());
            if (policy == null || !policy.entity().equals(type.getName()))
                throw new IllegalStateException("Unregistered entity: " + type.getName());
            var identity = new TreeSet<String>();
            var parents = new TreeSet<String>();
            for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass())
                for (var field : c.getDeclaredFields()) {
                    if (field.isSynthetic() || Modifier.isStatic(field.getModifiers())
                            || Modifier.isTransient(field.getModifiers()) || field.isAnnotationPresent(Transient.class)) continue;
                    if (IDENTITY.matcher(field.getName()).find()) identity.add(field.getName());
                    else if (PARENT.matcher(field.getName()).matches()) parents.add(field.getName());
                }
            if (!identity.equals(new TreeSet<>(policy.identityFields())))
                throw new IllegalStateException("Identity fields changed: " + annotation.name() + " " + identity);
            if (!parents.equals(new TreeSet<>(policy.parentFields())))
                throw new IllegalStateException("Parent fields changed: " + annotation.name() + " " + parents);
        }
        if (!byTable.isEmpty()) throw new IllegalStateException("Stale inventory entries: " + byTable.keySet());
    }
}
