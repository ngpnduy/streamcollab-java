package org.streamcollab.server.auth;

import java.io.Console;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Command-line helper that creates the Git-ignored account file with salted hashes.
 *
 * <pre>
 * AccountTool add  &lt;file&gt; &lt;user_id&gt; [display name...]   password: console prompt or $STREAMCOLLAB_NEW_PASSWORD
 * AccountTool demo &lt;file&gt; [count]                        alice, bob, carol + user01..userNN (default 20)
 *                                                       password: console prompt or $STREAMCOLLAB_DEMO_PASSWORD
 * AccountTool list &lt;file&gt;
 * Options (before the command): --iterations N
 * </pre>
 * Passwords are never accepted as command-line arguments (they would leak into shell history).
 */
public final class AccountTool {
    private AccountTool() {
    }

    public static void main(String[] args) throws IOException {
        int iterations = PasswordHasher.DEFAULT_ITERATIONS;
        List<String> rest = new ArrayList<>(Arrays.asList(args));
        if (rest.size() >= 2 && rest.get(0).equals("--iterations")) {
            iterations = Integer.parseInt(rest.get(1));
            rest = rest.subList(2, rest.size());
        }
        if (rest.size() < 2) {
            usage();
            return;
        }
        String cmd = rest.get(0);
        Path file = Path.of(rest.get(1));
        PasswordHasher hasher = new PasswordHasher(new SecureRandom());
        Map<String, Account> accounts = new LinkedHashMap<>();
        if (Files.exists(file)) {
            for (Account a : AccountStore.load(file).all()) {
                accounts.put(a.userId(), a);
            }
        }
        switch (cmd) {
            case "add" -> {
                if (rest.size() < 3) {
                    usage();
                    return;
                }
                String id = rest.get(2);
                String name = rest.size() > 3 ? String.join(" ", rest.subList(3, rest.size())) : id;
                char[] pw = readPassword("STREAMCOLLAB_NEW_PASSWORD", "Password for " + id + ": ");
                accounts.put(id, new Account(id, name, hasher.hash(pw, iterations), false));
                Arrays.fill(pw, '\0');
                AccountStore.save(file, accounts.values());
                System.out.println("Saved account " + id + " to " + file);
            }
            case "demo" -> {
                int count = rest.size() > 2 ? Integer.parseInt(rest.get(2)) : 20;
                char[] pw = readPassword("STREAMCOLLAB_DEMO_PASSWORD", "Password for all demo accounts: ");
                List<String[]> ids = new ArrayList<>();
                ids.add(new String[] {"alice", "Alice"});
                ids.add(new String[] {"bob", "Bob"});
                ids.add(new String[] {"carol", "Carol"});
                for (int i = 1; i <= count; i++) {
                    String id = String.format("user%02d", i);
                    ids.add(new String[] {id, "User " + i});
                }
                for (String[] entry : ids) {
                    accounts.put(entry[0], new Account(entry[0], entry[1], hasher.hash(pw, iterations), false));
                }
                Arrays.fill(pw, '\0');
                AccountStore.save(file, accounts.values());
                System.out.println("Saved " + ids.size() + " demo accounts to " + file + " (development use only)");
            }
            case "list" -> accounts.values().forEach(a ->
                    System.out.println(a.userId() + "\t" + a.displayName() + (a.disabled() ? "\t(disabled)" : "")));
            default -> usage();
        }
    }

    private static char[] readPassword(String envName, String prompt) {
        String env = System.getenv(envName);
        if (env != null && !env.isEmpty()) {
            return env.toCharArray();
        }
        Console console = System.console();
        if (console == null) {
            throw new IllegalStateException("No console available; set " + envName);
        }
        char[] first = console.readPassword(prompt);
        char[] second = console.readPassword("Repeat: ");
        if (first == null || first.length < 4 || !Arrays.equals(first, second)) {
            throw new IllegalArgumentException("Passwords empty, too short (<4) or not equal");
        }
        Arrays.fill(second, '\0');
        return first;
    }

    private static void usage() {
        System.out.println("""
                Usage: AccountTool [--iterations N] add  <file> <user_id> [display name]
                       AccountTool [--iterations N] demo <file> [count]
                       AccountTool list <file>
                Passwords: console prompt, or STREAMCOLLAB_NEW_PASSWORD / STREAMCOLLAB_DEMO_PASSWORD.""");
    }
}
