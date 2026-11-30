package com.oddin.oddsfeed.fakes;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/**
 * A stand-in for the odds feed: a real RabbitMQ broker in a container, set up the way the SDK
 * expects the feed to be, and a publisher that sends feed messages into it.
 *
 * <p>The SDK connects over TLS to the virtual host {@code /oddinfeed/<bookmaker id>}, logs in with
 * the access token as user name and an empty password, and binds a queue of its own to the
 * {@value #EXCHANGE} topic exchange. The broker here has that virtual host - for bookmaker 53, the
 * one the REST fake's whoami answer names - and both the feed and the replay exchange. It cannot
 * be faked in-process: the old SDK opens a real AMQP connection.
 *
 * <p>RabbitMQ's own user store refuses empty passwords, so the broker asks this class instead,
 * through its HTTP auth backend. Any user name is let in, to the one virtual host only, and every
 * connection is recorded as a {@link Login} - until {@link #refuseLogins()}, after which every
 * login is turned away the way a token the feed does not accept is.
 *
 * <p>Messages go in through the broker's management API rather than an AMQP client, so the fake
 * adds nothing to the classpath the SDK under test runs with.
 *
 * <p>{@link #pause()} freezes the broker without closing anything, the way a network failure looks
 * to the SDK; the broker's heartbeat is two seconds, so the SDK notices within a few.
 */
public final class FakeFeed implements AutoCloseable {

    /** The exchange live messages are published to. */
    public static final String EXCHANGE = "oddinfeed";

    /** The exchange replay sessions bind to; {@link #publishReplay} sends to it. */
    public static final String REPLAY_EXCHANGE = "oddinreplay";

    /** The bookmaker in the REST fake's whoami answer; the SDK derives the virtual host from it. */
    public static final int BOOKMAKER_ID = 53;

    /** Pinned by digest, like everything else the build pulls; the digest covers every platform. */
    private static final DockerImageName IMAGE = DockerImageName.parse(
            "rabbitmq:4.3.6-management" + "@sha256:cdf40d8cb363d145e377ed88d59696a42386ffe54b30125f10eb128b862eea95");

    private static final int AMQPS = 5671;
    private static final int MANAGEMENT = 15672;

    /** How the broker reaches a port on this machine; see {@link Testcontainers#exposeHostPorts}. */
    private static final String HOST_FROM_CONTAINER = "host.testcontainers.internal";

    /** The management API's own login, not a feed connection; kept out of {@link #logins()}. */
    private static final String PUBLISHER = "fake-feed-publisher";

    /** What the SDK binds a queue with for alives; its alive-only queue has no other binding. */
    private static final String ALIVE_BINDING = "-.-.-.alive.#";

    /** A binding's destination in the management API's answer; queue names need no JSON escapes. */
    private static final Pattern DESTINATION = Pattern.compile("\"destination\"\\s*:\\s*\"([^\"]*)\"");

    private final String virtualHost = "/oddinfeed/" + BOOKMAKER_ID;
    private final List<Login> logins = new CopyOnWriteArrayList<>();
    private final List<String> refusedLogins = new CopyOnWriteArrayList<>();
    private volatile boolean refusing;
    private volatile boolean refusingVirtualHost;
    private volatile Duration clockSkew = Duration.ZERO;
    private volatile boolean refusingResources;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    // HTTP/1.1: the default first asks to upgrade to HTTP/2, and the management API hangs up on that
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final HttpServer auth;
    private final GenericContainer<?> broker;
    private boolean paused;

    private FakeFeed(TestTls.Pem tls) throws IOException {
        auth = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        auth.setExecutor(executor);
        auth.createContext("/", this::authorize);
        auth.start();
        Testcontainers.exposeHostPorts(auth.getAddress().getPort());

        broker = new GenericContainer<>(IMAGE)
                .withAccessToHost(true)
                // Start as the image's own user rather than as root dropping to it. On some Docker setups
                // (colima, for one) the drop leaves the broker unable to read its Erlang cookie and it exits.
                .withCreateContainerCmdModifier(cmd -> cmd.withUser("rabbitmq"))
                .withCopyToContainer(Transferable.of(config()), "/etc/rabbitmq/conf.d/90-fake-feed.conf")
                .withCopyToContainer(
                        Transferable.of("[rabbitmq_management,rabbitmq_auth_backend_http]."),
                        "/etc/rabbitmq/enabled_plugins")
                .withCopyToContainer(Transferable.of(definitions()), "/etc/rabbitmq/fake-feed-definitions.json")
                .withCopyToContainer(Transferable.of(tls.certificate()), "/etc/rabbitmq/tls/cert.pem")
                .withCopyToContainer(Transferable.of(tls.privateKey()), "/etc/rabbitmq/tls/key.pem")
                .withExposedPorts(AMQPS, MANAGEMENT)
                .waitingFor(
                        Wait.forLogMessage(".*Server startup complete.*", 1).withStartupTimeout(Duration.ofMinutes(2)));
        try {
            broker.start();
        } catch (RuntimeException e) {
            stopLocal();
            throw e;
        }
    }

    public static FakeFeed start() {
        return start(TestTls.pem());
    }

    /** A fake feed whose broker presents this certificate rather than the fakes' own. */
    public static FakeFeed start(TestTls.Pem tls) {
        try {
            return new FakeFeed(tls);
        } catch (IOException e) {
            throw new UncheckedIOException("could not start the fake feed", e);
        }
    }

    /** What to pass to the SDK as its messaging host. */
    public String host() {
        return broker.getHost();
    }

    /** What to pass to the SDK as its messaging port: the broker's TLS listener. */
    public int port() {
        return broker.getMappedPort(AMQPS);
    }

    public String virtualHost() {
        return virtualHost;
    }

    /** Every connection the broker accepted so far, oldest first. A reconnect adds another. */
    public List<Login> logins() {
        return List.copyOf(logins);
    }

    /**
     * Refuses every feed login from now on, the way the broker answers a token it does not accept.
     * Connections already open stay open.
     */
    public void refuseLogins() {
        refusing = true;
    }

    /**
     * Refuses the virtual host to every feed login from now on, the way the broker answers a token
     * that has no access to it: the broker's reason then quotes the user name. Connections already
     * open stay open.
     */
    public void refuseVirtualHost() {
        refusingVirtualHost = true;
    }

    /**
     * Refuses every feed login's declaring of a queue or binding of one from now on, the way the
     * broker answers a user without the permission: the channel is closed with a reason that quotes
     * the user name, which for the SDK is its access token. Connections and channels already open
     * stay open; {@link #allowResources} undoes it.
     */
    public void refuseResources() {
        refusingResources = true;
    }

    /** Lets the feed's logins declare and bind again, as after {@link #refuseResources}. */
    public void allowResources() {
        refusingResources = false;
    }

    /** Lets logins and the virtual host in again, as after {@link #refuseLogins} or {@link #refuseVirtualHost}. */
    public void allowLogins() {
        refusing = false;
        refusingVirtualHost = false;
    }

    /** The user names of the logins refused so far, oldest first; for the SDK, its access token. */
    public List<String> refusedLogins() {
        return List.copyOf(refusedLogins);
    }

    /**
     * The AMQP connections open on the broker right now, as the broker lists them. Unlike
     * {@link #logins()} this shrinks when a client disconnects.
     */
    public List<Login> openConnections() {
        try {
            Container.ExecResult result = broker.execInContainer(
                    "rabbitmqctl", "list_connections", "--quiet", "--no-table-headers", "user", "vhost");
            if (result.getExitCode() != 0) {
                throw new IllegalStateException("rabbitmqctl list_connections failed: " + result.getStderr());
            }
            return result.getStdout()
                    .lines()
                    .filter(line -> !line.isBlank())
                    .map(line -> line.split("\t", 2))
                    .map(fields -> new Login(fields[0], fields.length > 1 ? fields[1] : ""))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("could not list the broker's connections", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while listing the broker's connections", e);
        }
    }

    /**
     * Closes every client connection, as a broker restart or a network cut would look to a client
     * that reconnects.
     */
    public void closeConnections() {
        rabbitmqctl("close_all_connections", "--global", "closed by the fake feed");
    }

    /**
     * Limits the virtual host to this many connections, as a broker at its limit refuses more; -1
     * for no limit.
     */
    public void limitConnections(int connections) {
        rabbitmqctl("set_vhost_limits", "-p", virtualHost(), "{\"max-connections\": " + connections + "}");
    }

    /** Removes an exchange, as a broker misconfigured for a while would be; see {@link #restoreExchange}. */
    public void removeExchange(String exchange) {
        management("DELETE", "/api/exchanges/" + URLEncoder.encode(virtualHost, UTF_8) + "/" + exchange, null);
    }

    /** Declares a removed exchange again, a durable topic exchange as the feed's are. */
    public void restoreExchange(String exchange) {
        management(
                "PUT",
                "/api/exchanges/" + URLEncoder.encode(virtualHost, UTF_8) + "/" + exchange,
                "{\"type\":\"topic\",\"durable\":true}");
    }

    /** The queues the broker named for its clients: their exclusive queues. */
    public List<String> clientQueues() {
        return rabbitmqctl("list_queues", "--quiet", "--no-table-headers", "-p", virtualHost(), "name")
                .lines()
                .map(String::trim)
                .filter(queue -> queue.startsWith("amq.gen-"))
                .toList();
    }

    /**
     * The client queues bound to the {@value #EXCHANGE} exchange: what a message published now is
     * routed to. Read from the bindings, as the exchange routes by them, rather than from the
     * queues: a queue whose process has stopped stays here until the broker deletes its record.
     */
    public List<String> boundQueues() {
        String bindings = management(
                "GET",
                "/api/exchanges/" + URLEncoder.encode(virtualHost, UTF_8) + "/" + EXCHANGE + "/bindings/source",
                null);
        return DESTINATION
                .matcher(bindings)
                .results()
                .map(match -> match.group(1))
                .filter(queue -> queue.startsWith("amq.gen-"))
                .distinct()
                .toList();
    }

    /**
     * Waits until none of these queues is {@linkplain #boundQueues bound} any more, or {@code wait}
     * is over.
     *
     * <p>A connection that goes without closing, as when its client gives up on a {@linkplain
     * #pause paused} broker, takes its exclusive queues with it once the broker notices: each queue's
     * process stops first, and its record and bindings are deleted a moment later, in a step of
     * their own. A message routed to such a queue in between goes to a process that is gone, the
     * broker does not confirm it, and {@link #publish(String)} fails with the broker's "Check queue
     * limits". Once the bindings have gone, nothing is routed to those queues.
     *
     * @return whether they all went
     */
    public boolean awaitUnbound(Collection<String> queues, Duration wait) throws InterruptedException {
        long deadline = System.nanoTime() + wait.toNanos();
        while (boundQueues().stream().anyMatch(queues::contains)) {
            if (System.nanoTime() >= deadline) {
                return false;
            }
            Thread.sleep(20);
        }
        return true;
    }

    /** The deliveries the clients' queues have handed out and not had acknowledged, all together. */
    public long unacknowledged() {
        return queueCounts("messages_unacknowledged");
    }

    /** The messages waiting in the clients' queues for the broker to hand out, all together: the broker's backlog. */
    public long ready() {
        return queueCounts("messages_ready");
    }

    private long queueCounts(String column) {
        return rabbitmqctl("list_queues", "--quiet", "--no-table-headers", "-p", virtualHost(), "name", column)
                .lines()
                .map(String::trim)
                .filter(line -> line.startsWith("amq.gen-"))
                .mapToLong(line -> Long.parseLong(
                        line.substring(line.lastIndexOf('\t') + 1).trim()))
                .sum();
    }

    private String management(String method, String path, String body) {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://" + broker.getHost() + ":" + broker.getMappedPort(MANAGEMENT) + path))
                .header(
                        "Authorization",
                        "Basic " + Base64.getEncoder().encodeToString((PUBLISHER + ":" + PUBLISHER).getBytes(UTF_8)))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10))
                .method(
                        method,
                        body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException(
                        method + " " + path + " failed: " + response.statusCode() + " " + response.body());
            }
            return response.body();
        } catch (IOException e) {
            throw new UncheckedIOException(method + " " + path + " failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted: " + method + " " + path, e);
        }
    }

    /**
     * Deletes every queue the broker named - the exclusive queues its clients declared - as an
     * operator or a broker policy might, leaving the connections open.
     */
    public void deleteClientQueues() {
        for (String queue : clientQueues()) {
            rabbitmqctl("delete_queue", "-p", virtualHost(), queue);
        }
    }

    /**
     * The client queues bound to the {@value #EXCHANGE} exchange for more than alives: one per
     * session, without the queue the SDK binds to alives only.
     */
    public List<String> sessionQueues() {
        return rabbitmqctl(
                        "list_bindings",
                        "--quiet",
                        "--no-table-headers",
                        "-p",
                        virtualHost(),
                        "source_name",
                        "destination_name",
                        "routing_key")
                .lines()
                .map(line -> line.split("\t", -1))
                .filter(fields -> fields.length == 3
                        && fields[0].equals(EXCHANGE)
                        && fields[1].startsWith("amq.gen-")
                        && !fields[2].equals(ALIVE_BINDING))
                .map(fields -> fields[1])
                .distinct()
                .toList();
    }

    /**
     * Deletes the {@linkplain #sessionQueues sessions' queues}, as an operator or a broker policy
     * might, leaving the alive-only queue and the connection open. The broker cancels the consumers
     * of a deleted queue; the channels stay open.
     */
    public void deleteSessionQueues() {
        for (String queue : sessionQueues()) {
            rabbitmqctl("delete_queue", "-p", virtualHost(), queue);
        }
    }

    /**
     * The client properties of the open connections, as rabbitmqctl prints them: one line per
     * connection, with its name first.
     */
    public List<String> connectionProperties() {
        return rabbitmqctl("list_connections", "--quiet", "--no-table-headers", "name", "client_properties")
                .lines()
                .filter(line -> !line.isBlank())
                .toList();
    }

    private String rabbitmqctl(String... arguments) {
        var command = new String[arguments.length + 1];
        command[0] = "rabbitmqctl";
        System.arraycopy(arguments, 0, command, 1, arguments.length);
        try {
            Container.ExecResult result = broker.execInContainer(command);
            if (result.getExitCode() != 0) {
                throw new IllegalStateException("rabbitmqctl " + arguments[0] + " failed: " + result.getStderr());
            }
            return result.getStdout();
        } catch (IOException e) {
            throw new UncheckedIOException("could not run rabbitmqctl " + arguments[0], e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted running rabbitmqctl " + arguments[0], e);
        }
    }

    /**
     * Publishes a vendored feed fixture as the live feed would; see {@link #publish(String)}.
     *
     * @param name the path under the fixtures directory, e.g. {@code "feed/alive/alive.xml"}
     */
    public boolean publishFixture(String name) {
        return publish(Fixtures.read(name));
    }

    /**
     * Publishes a feed message as the live feed would: the routing key comes from the message
     * (see {@link #routingKey}) and its {@code timestamp} is set to now, by the producers' clock
     * (see {@link #skewClock}). The SDK judges producer health by message age, so a fixture's fixed
     * timestamp would read as a feed long behind.
     *
     * @return whether the broker routed it to at least one queue; false when no SDK is bound for it
     */
    public boolean publish(String message) {
        return publishStamped(EXCHANGE, message, FakeFeed::routingKey);
    }

    /**
     * Publishes a feed message as the live feed would for one SDK node: like {@link #publish(String)},
     * with the node id in the routing key (see {@link #routingKey(String, int)}). An SDK built with
     * that node id takes it, and one built with another does not; one with no node id takes a data
     * message or an alive, but not a snapshot complete.
     *
     * @return whether the broker routed it to at least one queue
     */
    public boolean publishToNode(int node, String message) {
        return publishStamped(EXCHANGE, message, stamped -> routingKey(stamped, node));
    }

    /**
     * Sets how far the producers' clock is from this machine's: from now on, {@link #publish(String)},
     * {@link #publishToNode} and {@link #publishReplay} stamp a message, and its AMQP timestamp, with
     * now plus this offset. Positive is a producer ahead of the SDK, negative one behind it; zero,
     * the start, is a clock that agrees. The SDK's own receipt time is never moved, so the offset is
     * what it has to measure on the alives. {@link #publishAsIs} and {@link #publish(String, String)}
     * keep the stamp they are given.
     */
    public void skewClock(Duration offset) {
        clockSkew = requireNonNull(offset, "offset");
    }

    /** The offset {@link #skewClock} set; zero when none. */
    public Duration clockSkew() {
        return clockSkew;
    }

    /**
     * The message with its root element's {@code timestamp} set to {@code now} plus {@code skew}; as
     * it is when it carries none.
     */
    static String stamped(String message, long now, Duration skew) {
        return FeedMessages.ROOT_TIMESTAMP.matcher(message).find()
                ? FeedMessages.stampedAt(message, now + skew.toMillis())
                : message;
    }

    /**
     * Publishes a feed message with the routing key the live feed would use, keeping its own
     * timestamp; for a message stamped in the past, see {@link FeedMessages#stampedAt}.
     *
     * @return whether the broker routed it to at least one queue
     */
    public boolean publishAsIs(String message) {
        return publish(routingKey(message), message);
    }

    /**
     * Publishes the message exactly as given, with this routing key, to the {@value #EXCHANGE}
     * exchange. Fails while the broker is paused.
     *
     * @return whether the broker routed it to at least one queue
     */
    public boolean publish(String routingKey, String message) {
        return publish(EXCHANGE, routingKey, message, System.currentTimeMillis());
    }

    /**
     * Publishes a feed message as a replay would: like {@link #publish(String)}, stamped with the
     * producers' now, but to the {@value #REPLAY_EXCHANGE} exchange that replay sessions bind to.
     *
     * @return whether the broker routed it to at least one queue
     */
    public boolean publishReplay(String message) {
        return publishStamped(REPLAY_EXCHANGE, message, FakeFeed::routingKey);
    }

    /** Stamps the message by the producers' clock, reading it once, and publishes it with its key. */
    private boolean publishStamped(String exchange, String message, UnaryOperator<String> routingKey) {
        long now = System.currentTimeMillis();
        var skew = clockSkew;
        var stamped = stamped(message, now, skew);
        return publish(exchange, routingKey.apply(stamped), stamped, now + skew.toMillis());
    }

    /**
     * Publishes the bytes exactly as given, with this routing key, to the {@value #EXCHANGE} exchange,
     * and the AMQP content encoding property set to the given value, or left out when it is null.
     *
     * @return whether the broker routed it to at least one queue
     */
    public boolean publish(String routingKey, byte[] payload, String contentEncoding) {
        return post(
                EXCHANGE,
                routingKey,
                "\"payload\":" + json(Base64.getEncoder().encodeToString(payload)) + ",\"payload_encoding\":\"base64\"",
                contentEncoding == null ? "" : ",\"content_encoding\":" + json(contentEncoding),
                System.currentTimeMillis());
    }

    /** @param sentAt the AMQP timestamp, epoch millis; the broker keeps whole seconds */
    private boolean publish(String exchange, String routingKey, String message, long sentAt) {
        return post(
                exchange, routingKey, "\"payload\":" + json(message) + ",\"payload_encoding\":\"string\"", "", sentAt);
    }

    private boolean post(String exchange, String routingKey, String payload, String extraProperties, long sentAt) {
        String body = "{\"routing_key\":" + json(routingKey)
                + "," + payload
                + ",\"properties\":{\"timestamp\":" + Math.floorDiv(sentAt, 1000)
                + ",\"content_type\":\"application/xml\"" + extraProperties + "}}";
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + broker.getHost() + ":"
                        + broker.getMappedPort(MANAGEMENT) + "/api/exchanges/"
                        + URLEncoder.encode(virtualHost, UTF_8) + "/" + exchange + "/publish"))
                .header(
                        "Authorization",
                        "Basic " + Base64.getEncoder().encodeToString((PUBLISHER + ":" + PUBLISHER).getBytes(UTF_8)))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("the broker refused to publish to " + routingKey + ": "
                        + response.statusCode() + " " + response.body());
            }
            return response.body().replace(" ", "").contains("\"routed\":true");
        } catch (IOException e) {
            throw new UncheckedIOException("could not publish to " + routingKey, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while publishing to " + routingKey, e);
        }
    }

    /**
     * The routing key the feed sends this message with, in eight dot-separated parts: priority,
     * prematch, live, message type, sport id, event type, event id, node id. For example
     * {@code hi.-.live.odds_change.-.od:match.198314.-}.
     *
     * <p>Producer 1 is prematch and 2 live, as in the producers fixture; any other is neither.
     * Messages do not carry the sport, so that part is {@code -}, which the SDK accepts; the node id
     * is {@code -}, meaning any SDK node. Alive and snapshot complete are system messages, with
     * {@code -} everywhere but the type. A test that needs another key passes it to
     * {@link #publish(String, String)}.
     */
    public static String routingKey(String message) {
        return routingKey(message, "-");
    }

    /**
     * The routing key the feed sends this message with for one SDK node: {@link #routingKey(String)}
     * with the node id as its last part. A session bound with that node id takes it, and another
     * node's session does not. A session with no node id takes what is addressed to any node, but for
     * a snapshot complete, which it takes only when addressed to no node, as the session of a node
     * takes only the one addressed to it. Alives are taken by every session whatever their node.
     *
     * @param node the node id, as the SDK's {@code setSDKNodeId} takes it
     */
    public static String routingKey(String message, int node) {
        return routingKey(message, Integer.toString(node));
    }

    private static String routingKey(String message, String node) {
        try {
            XMLStreamReader xml = XMLInputFactory.newFactory().createXMLStreamReader(new StringReader(message));
            try {
                xml.nextTag();
                String type = xml.getLocalName();
                if (type.equals("alive") || type.equals("snapshot_complete")) {
                    return "-.-.-." + type + ".-.-.-." + node;
                }
                String scope = switch (String.valueOf(xml.getAttributeValue(null, "product"))) {
                    case "1" -> "pre.-";
                    case "2" -> "-.live";
                    default -> "-.-";
                };
                String event = xml.getAttributeValue(null, "event_id");
                int split = event == null ? -1 : event.lastIndexOf(':');
                String eventPart = split < 0 ? "-.-" : event.substring(0, split) + "." + event.substring(split + 1);
                return "hi." + scope + "." + type + ".-." + eventPart + "." + node;
            } finally {
                xml.close();
            }
        } catch (XMLStreamException e) {
            throw new IllegalArgumentException("not a feed message: " + message, e);
        }
    }

    /**
     * Freezes the broker: connections stay open but nothing moves, as when the network drops. The
     * SDK notices when heartbeats stop, within a few seconds.
     */
    public synchronized void pause() {
        broker.getDockerClient().pauseContainerCmd(broker.getContainerId()).exec();
        paused = true;
    }

    /**
     * Unfreezes the broker. The SDK reconnects on its own schedule; {@link #logins()} shows when. A
     * connection the SDK gave up on while the broker was paused is taken down now, and its queues
     * with it; see {@link #awaitUnbound} before publishing.
     */
    public synchronized void resume() {
        broker.getDockerClient().unpauseContainerCmd(broker.getContainerId()).exec();
        paused = false;
    }

    @Override
    public synchronized void close() {
        try {
            if (paused) {
                resume();
            }
            broker.stop();
        } finally {
            stopLocal();
        }
    }

    /** What runs in this JVM: the auth server, its threads and the publisher's client. */
    private void stopLocal() {
        try {
            http.close();
        } finally {
            auth.stop(0);
            executor.shutdownNow();
        }
    }

    /**
     * One connection the broker accepted.
     *
     * @param username the user name it logged in with; for the SDK, the access token
     * @param virtualHost the virtual host it opened
     */
    public record Login(String username, String virtualHost) {}

    /**
     * Answers the broker's HTTP auth backend. It asks with GET and query parameters, and takes
     * "allow" (optionally followed by tags) or "deny" as the whole answer.
     */
    private void authorize(HttpExchange exchange) throws IOException {
        try (exchange) {
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            String username = query.getOrDefault("username", "");
            String answer = switch (exchange.getRequestURI().getPath()) {
                // the management API only lets tagged users in
                case "/user" -> {
                    if (username.equals(PUBLISHER)) {
                        yield "allow administrator";
                    }
                    if (refusing) {
                        refusedLogins.add(username);
                        yield "deny";
                    }
                    yield "allow";
                }
                case "/vhost" -> {
                    if (!virtualHost.equals(query.get("vhost"))) {
                        yield "deny";
                    }
                    if (refusingVirtualHost && !username.equals(PUBLISHER)) {
                        refusedLogins.add(username);
                        yield "deny";
                    }
                    if (!username.equals(PUBLISHER)) {
                        logins.add(new Login(username, query.get("vhost")));
                    }
                    yield "allow";
                }
                case "/resource" -> refusingResources && !username.equals(PUBLISHER) ? "deny" : "allow";
                case "/topic" -> "allow";
                default -> "deny";
            };
            byte[] body = answer.getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private String config() {
        String auth =
                "http://" + HOST_FROM_CONTAINER + ":" + this.auth.getAddress().getPort();
        return String.join(
                "\n",
                "listeners.ssl.default = " + AMQPS,
                "ssl_options.certfile = /etc/rabbitmq/tls/cert.pem",
                "ssl_options.keyfile = /etc/rabbitmq/tls/key.pem",
                "ssl_options.verify = verify_none",
                "ssl_options.fail_if_no_peer_cert = false",
                "auth_backends.1 = http",
                "auth_http.user_path = " + auth + "/user",
                "auth_http.vhost_path = " + auth + "/vhost",
                "auth_http.resource_path = " + auth + "/resource",
                "auth_http.topic_path = " + auth + "/topic",
                // the client default is a minute, far too slow for a paused broker to register in a test
                "heartbeat = 2",
                "load_definitions = /etc/rabbitmq/fake-feed-definitions.json",
                "");
    }

    private String definitions() {
        return """
        {
          "vhosts": [{"name": %1$s}],
          "exchanges": [
            {"name": %2$s, "vhost": %1$s, "type": "topic", "durable": true,
             "auto_delete": false, "internal": false, "arguments": {}},
            {"name": %3$s, "vhost": %1$s, "type": "topic", "durable": true,
             "auto_delete": false, "internal": false, "arguments": {}}
          ]
        }
        """.formatted(json(virtualHost), json(EXCHANGE), json(REPLAY_EXCHANGE));
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> parameters = new HashMap<>();
        if (raw != null) {
            for (String pair : raw.split("&", -1)) {
                int eq = pair.indexOf('=');
                String name = eq < 0 ? pair : pair.substring(0, eq);
                String value = eq < 0 ? "" : pair.substring(eq + 1);
                parameters.put(URLDecoder.decode(name, UTF_8), URLDecoder.decode(value, UTF_8));
            }
        }
        return parameters;
    }

    private static String json(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }
}
