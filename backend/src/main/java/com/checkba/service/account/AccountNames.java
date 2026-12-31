// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.config.DesktopMode;
import com.checkba.repository.UserRepository;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * The name shown next to what somebody did (dev-board#2715): "deleted user" once their account is gone. Decided by
 * account number, or by the address in a version; never by the name, which somebody else may share. Only for the
 * server: a desktop's own user table does not hold the colleagues it shows, so there names stay as recorded.
 */
@Component
public class AccountNames {
    /** What the executor writes over a recorded name; {@code LocalIdentityService.displayNameOf} shows it in the reader's language. */
    public static final String DELETED = "已注销用户";

    private static final String ON_THE_SERVER = "@collab.aiworkdeck.local";
    private static final String BY_USERNAME = "@local.aiworkdeck.local";
    private static final long KEEP_NANOS = 30_000_000_000L;
    private static final int MAX = 10_000;

    private final UserRepository users;
    private final Environment environment;
    /** Accounts seen to exist, by number or username. An account closed since then keeps its name for up to 30 seconds. */
    private final Map<Object, Long> here = new ConcurrentHashMap<>();

    public AccountNames(UserRepository users, Environment environment) {
        this.users = users;
        this.environment = environment;
    }

    public static String deleted() {
        return AccountClosureText.get("identity.deleted", Map.of());
    }

    /** {@code names} is null where a class is built by hand in a test. */
    public static String shown(AccountNames names, Long userId, String recorded) {
        return names != null && names.gone(userId) ? deleted() : recorded;
    }

    /** A username recorded as somebody's name. Only bridged ones can be told apart from other text. */
    public static String shownUsername(AccountNames names, String username) {
        return names != null && names.bridgedAndGone(username) ? deleted() : username;
    }

    /** Who signed a version. Git itself is never rewritten; addresses that name no account of this server stay as they are. */
    public static String author(AccountNames names, String name, String email) {
        if (names == null || email == null) return name;
        boolean gone = email.endsWith(ON_THE_SERVER) ? names.usernameGone(email.substring(0, email.length() - ON_THE_SERVER.length()))
                : email.endsWith(BY_USERNAME) && names.bridgedAndGone(email.substring(0, email.length() - BY_USERNAME.length()));
        return gone ? deleted() : name;
    }

    public boolean gone(Long userId) {
        return userId != null && userId > 0 && missing(userId, () -> users.existsById(userId));
    }

    private boolean bridgedAndGone(String username) {
        return username != null && username.startsWith(AwdkLoginService.USERNAME_PREFIX) && usernameGone(username);
    }

    private boolean usernameGone(String username) {
        return !username.isBlank() && missing(username, () -> users.findByUsername(username).isPresent());
    }

    private boolean missing(Object key, BooleanSupplier exists) {
        if (DesktopMode.isDesktop(environment)) return false;
        Long seen = here.get(key);
        if (seen != null && System.nanoTime() - seen < KEEP_NANOS) return false;
        if (!exists.getAsBoolean()) {
            here.remove(key);
            return true;
        }
        if (here.size() >= MAX) here.clear();
        here.put(key, System.nanoTime());
        return false;
    }
}
