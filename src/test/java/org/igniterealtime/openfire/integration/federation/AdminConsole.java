package org.igniterealtime.openfire.integration.federation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Drives the admin console of one Openfire server over HTTP, as a browser would: logs in as the administrator, and
 * posts the forms of the pages that change settings that cannot be changed over XMPP, with the CSRF token that each page
 * hands out.
 *
 * Used by the FMUC tests to change the federation settings of a room (its Federation page) and a system property (the
 * System Properties page), and to read what a room's Federation and Occupants pages show. Each server has its own
 * instance: the consoles of both servers are on localhost, so they would otherwise share cookies.
 *
 * A session that the server no longer knows, such as after the server was restarted, is replaced by logging in again.
 */
public class AdminConsole {
    private static final Logger logger = LoggerFactory.getLogger(AdminConsole.class);

    private static final String USERNAME = "admin";
    private static final String PASSWORD = "admin";

    // The cookie in which a page hands out its CSRF token, which a form post must send back as the parameter "csrf".
    private static final String CSRF_COOKIE = "csrf";

    // How long the console is retried for while it does not accept connections (for example, while its server starts).
    private static final Duration UNREACHABLE_WAIT = Duration.ofMinutes(2);

    private static final Pattern CSRF_FIELD = Pattern.compile("name=\"csrf\" value=\"([^\"]*)\"");
    private static final Pattern PROPERTY_SAVED = Pattern.compile("The property \\S+ was (created|updated)");

    private final String base;
    private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
    private final HttpClient client;

    /**
     * @param port the port of the admin console (HTTP) on localhost
     */
    public AdminConsole(final int port) {
        this.base = "http://localhost:" + port + "/";
        this.client = HttpClient.newBuilder()
                .cookieHandler(cookies)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /**
     * Saves a system property on the System Properties page, as an administrator who types its name and value and
     * clicks Save would.
     *
     * @throws IllegalStateException if the page does not report the property as saved
     */
    public void setSystemProperty(final String name, final String value) throws IOException, InterruptedException {
        get("server-properties.jsp");
        final Map<String, String> form = new LinkedHashMap<>();
        form.put("csrf", csrfCookie());
        form.put("action", "save");
        form.put("key", name);
        form.put("value", value);
        form.put("encrypt", "false");
        final HttpResponse<String> response = post("server-properties.jsp", form);
        final String page = follow(response);
        if (!PROPERTY_SAVED.matcher(page).find()) {
            throw new IllegalStateException("The admin console at " + base + " did not report system property " + name + " as saved (HTTP " + response.statusCode() + ").");
        }
        logger.info("Admin console {}: system property {} set to {}.", base, name, value);
    }

    /**
     * Saves the Federation page of a room (muc-room-federation.jsp), as an administrator who ticks or clears "Allow
     * federation", fills in the outbound peer (the room this room joins), and clicks Save would.
     *
     * @param room          the address of the room
     * @param enabled       whether federation is allowed for the room
     * @param outboundPeer  the address of the room that this room joins, or {@code null} for none
     * @throws IllegalStateException if the page does not report the settings as saved
     */
    public void setRoomFederation(final String room, final boolean enabled, final String outboundPeer) throws IOException, InterruptedException {
        final String page = "muc-room-federation.jsp";
        get(page + "?roomJID=" + encode(room));
        final Map<String, String> form = new LinkedHashMap<>();
        form.put("roomJID", room);
        form.put("csrf", csrfCookie());
        form.put("save", "true");
        if (enabled) {
            form.put("fmuc-enabled", "on");
        }
        form.put("roomconfig_fmuc_outbound_jid", outboundPeer == null ? "" : outboundPeer);
        final HttpResponse<String> response = post(page, form);
        final String location = response.headers().firstValue("Location").orElse("");
        if (response.statusCode() != 302 || !location.contains("success=true")) {
            throw new IllegalStateException("The admin console at " + base + " did not save the federation settings of " + room
                    + " (HTTP " + response.statusCode() + ", Location '" + location + "').");
        }
        logger.info("Admin console {}: federation of {} set to enabled={}, outbound peer={}.", base, room, enabled, outboundPeer);
    }

    /**
     * The text of the Federation page of a room (its HTML with the tags removed), which lists the room's ongoing
     * federation: the room it joined, and the rooms that joined it.
     */
    public String roomFederationText(final String room) throws IOException, InterruptedException {
        final String html = get("muc-room-federation.jsp?roomJID=" + encode(room));
        return html.replaceAll("(?s)<script.*?</script>", " ")
                .replaceAll("<[^>]+>", " ")
                .replace("&#64;", "@")
                .replaceAll("\\s+", " ")
                .trim();
    }

    /**
     * How many occupants of a room have a nickname, as the room's Occupants page lists them (one row per occupant that
     * the server holds, with the occupant's nickname in a cell of its own). Unlike a client, which keeps one entry per
     * nickname, this shows whether the server holds the same nickname twice.
     */
    public int occupantsWithNickname(final String room, final String nickname) throws IOException, InterruptedException {
        final String html = get("muc-room-occupants.jsp?roomJID=" + encode(room));
        final Matcher cell = Pattern.compile("<td>\\s*" + Pattern.quote(nickname) + "\\s*</td>").matcher(html);
        int count = 0;
        while (cell.find()) {
            count++;
        }
        return count;
    }

    /**
     * Gets a page, logging in first when the session is not (or no longer) logged in.
     *
     * @return the page's HTML
     */
    private String get(final String path) throws IOException, InterruptedException {
        HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(base + path)).GET().build());
        if (isLoginRedirect(response)) {
            login();
            response = send(HttpRequest.newBuilder(URI.create(base + path)).GET().build());
        }
        if (response.statusCode() != 200) {
            throw new IllegalStateException("GET " + base + path + ": HTTP " + response.statusCode());
        }
        return response.body();
    }

    private String follow(final HttpResponse<String> response) throws IOException, InterruptedException {
        if (response.statusCode() == 301 || response.statusCode() == 302) {
            final String location = response.headers().firstValue("Location").orElseThrow();
            return get(location.substring(location.lastIndexOf('/') + 1));
        }
        return response.body();
    }

    private void login() throws IOException, InterruptedException {
        // A fresh session: the old one is no longer valid.
        cookies.getCookieStore().removeAll();
        final String page = send(HttpRequest.newBuilder(URI.create(base + "login.jsp")).GET().build()).body();
        final Matcher csrf = CSRF_FIELD.matcher(page);
        if (!csrf.find()) {
            throw new IllegalStateException("The login page of " + base + " has no CSRF token.");
        }
        final Map<String, String> form = new LinkedHashMap<>();
        form.put("username", USERNAME);
        form.put("password", PASSWORD);
        form.put("login", "true");
        form.put("url", "");
        form.put("csrf", csrf.group(1));
        final HttpResponse<String> response = post("login.jsp", form);
        if (response.statusCode() != 302 || response.headers().firstValue("Location").orElse("").contains("login.jsp")) {
            throw new IllegalStateException("Could not log in to the admin console at " + base + " (HTTP " + response.statusCode() + ").");
        }
    }

    private HttpResponse<String> post(final String path, final Map<String, String> form) throws IOException, InterruptedException {
        final String body = form.entrySet().stream()
                .map(field -> encode(field.getKey()) + "=" + encode(field.getValue()))
                .collect(Collectors.joining("&"));
        return send(HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build());
    }

    /**
     * Sends a request, retrying while the console does not accept connections.
     */
    private HttpResponse<String> send(final HttpRequest request) throws IOException, InterruptedException {
        final Instant deadline = Instant.now().plus(UNREACHABLE_WAIT);
        while (true) {
            try {
                return client.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (IOException e) {
                // A refused connection, or one that the server closes while it starts.
                if (Instant.now().isAfter(deadline)) {
                    throw e;
                }
                Thread.sleep(1_000);
            }
        }
    }

    private static boolean isLoginRedirect(final HttpResponse<String> response) {
        return (response.statusCode() == 301 || response.statusCode() == 302)
                && response.headers().firstValue("Location").orElse("").contains("login.jsp");
    }

    private String csrfCookie() {
        return cookies.getCookieStore().getCookies().stream()
                .filter(cookie -> CSRF_COOKIE.equals(cookie.getName()))
                .map(HttpCookie::getValue)
                .reduce((first, second) -> second)
                .orElseThrow(() -> new IllegalStateException("The admin console at " + base + " handed out no CSRF cookie."));
    }

    private static String encode(final String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
