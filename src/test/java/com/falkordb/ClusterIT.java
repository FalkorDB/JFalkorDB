package com.falkordb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.falkordb.exceptions.GraphException;
import com.falkordb.graph_entities.Node;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.commands.ProtocolCommand;
import redis.clients.jedis.exceptions.JedisMovedDataException;
import redis.clients.jedis.util.JedisClusterCRC16;
import redis.clients.jedis.util.SafeEncoder;

/**
 * Runs the driver against a real three-primary Redis Cluster.
 *
 * <p>Graph names hash to different slots, so a driver that did not follow the cluster topology would
 * hit {@code MOVED} errors on the graphs owned by nodes other than the one it connected to. Every test
 * therefore touches many graphs, and {@link #graphsSpanEveryPrimary} checks the names used really do
 * land on all three nodes.
 */
public class ClusterIT {

    private static final int GRAPHS = 24;
    private static final String PREFIX = "cluster-it-";

    private Driver driver;

    @BeforeEach
    public void setUp() {
        driver = TestProtocol.driver(ClusterTestServer.seedHost(), ClusterTestServer.seedPort());
    }

    @AfterEach
    public void tearDown() throws Exception {
        for (int i = 0; i < GRAPHS; i++) {
            try {
                driver.graph(PREFIX + i).deleteGraph();
            } catch (RuntimeException ignored) {
                // the graph was never created
            }
        }
        driver.close();
    }

    @Test
    public void graphsSpanEveryPrimary() {
        List<Object[]> ranges = new ArrayList<>(); // {start, end, owner "host:port"}
        List<Object> owned;
        try (Jedis node = new Jedis(ClusterTestServer.seedHost(), ClusterTestServer.seedPort())) {
            owned = node.clusterSlots();
        }
        for (Object range : owned) {
            List<?> entry = (List<?>) range;
            List<?> primary = (List<?>) entry.get(2);
            Object host = primary.get(0);
            String owner = (host instanceof byte[] ? SafeEncoder.encode((byte[]) host) : String.valueOf(host)) + ":"
                    + primary.get(1);
            ranges.add(new Object[] {entry.get(0), entry.get(1), owner});
        }
        Set<Object> owners = new HashSet<>();
        for (int i = 0; i < GRAPHS; i++) {
            int slot = JedisClusterCRC16.getSlot(PREFIX + i);
            for (Object[] range : ranges) {
                if (slot >= (Long) range[0] && slot <= (Long) range[1]) {
                    owners.add(range[2]);
                }
            }
        }
        assertEquals(3, owners.size(), "the test graph names must land on all three primaries");
    }

    @Test
    public void aGraphAnotherClientRecreatedIsDecodedOnTheNodeThatOwnsIt() throws Exception {
        // FalkorDB 6.2+ sends a reply's names when the cached ones are stale, so the reader decodes the recreated
        // graph's names; an older server doesn't, and the reader decodes its ids with the names it cached.
        // ServerVersion, not TestServer, which would start a standalone container this test doesn't use
        boolean sendsSchemaHash =
                ServerVersion.sendsSchemaHash(ClusterTestServer.seedHost(), ClusterTestServer.seedPort());
        try (Driver writerDriver = TestProtocol.driver(ClusterTestServer.seedHost(), ClusterTestServer.seedPort())) {
            for (int i = 0; i < GRAPHS; i++) {
                GraphContextGenerator reader = driver.graph(PREFIX + i);
                GraphContextGenerator writer = writerDriver.graph(PREFIX + i);
                writer.query("CREATE (:Person {name: 'Alice'})");
                assertEquals(
                        "Person", onlyNode(reader.query("MATCH (n) RETURN n")).getLabel(0));

                writer.deleteGraph();
                writer.query("CREATE (:Movie {title: 'Heat'})");

                Node node = onlyNode(reader.readOnlyQuery("MATCH (n) RETURN n"));
                assertEquals(sendsSchemaHash ? "Movie" : "Person", node.getLabel(0), PREFIX + i);
                assertEquals(
                        "Heat",
                        node.getProperty(sendsSchemaHash ? "title" : "name").getValue(),
                        PREFIX + i);
            }
        }
    }

    private static Node onlyNode(ResultSet resultSet) {
        assertEquals(1, resultSet.size());
        return resultSet.iterator().next().getValue(0, Node.class);
    }

    @Test
    public void queriesReachTheNodeThatOwnsTheGraphWhateverTheSeedIs() {
        for (int i = 0; i < GRAPHS; i++) {
            GraphContextGenerator graph = driver.graph(PREFIX + i);
            graph.query("CREATE (:Person {id: " + i + "})");
            ResultSet read = graph.readOnlyQuery("MATCH (p:Person) RETURN p.id");
            assertEquals(1, read.size());
            assertEquals(Long.valueOf(i), read.iterator().next().getValue(0));
        }
    }

    @Test
    public void explicitStartupNodesBehaveLikeAutoDetection() throws Exception {
        try (Driver explicit = TestProtocol.assertResp2(
                FalkorDB.builder().cluster(ClusterTestServer.nodes()).build())) {
            for (int i = 0; i < GRAPHS; i++) {
                explicit.graph(PREFIX + i).query("CREATE (:Person {id: " + i + "})");
            }
            for (int i = 0; i < GRAPHS; i++) {
                ResultSet read = driver.graph(PREFIX + i).readOnlyQuery("MATCH (p:Person) RETURN count(p)");
                assertEquals(1L, (long) read.iterator().next().<Long>getValue(0));
            }
        }
    }

    @Test
    public void explicitStartupNodesTolerateAnUnreachableOne() throws Exception {
        List<String> nodes = new ArrayList<>();
        nodes.add("127.0.0.1:1"); // nothing listens here
        nodes.addAll(ClusterTestServer.nodes());
        try (Driver explicit = FalkorDB.builder().cluster(nodes).build()) {
            explicit.graph(PREFIX + 0).query("CREATE (:Person)");
        }
    }

    @Test
    public void autoDetectionCanBeSwitchedOff() throws Exception {
        // With detection off the driver is a plain single-node client, so a graph that the seed node
        // does not own is answered with a redirect, surfaced as a GraphException.
        try (Driver direct = TestProtocol.assertResp2(FalkorDB.builder()
                .host(ClusterTestServer.seedHost())
                .port(ClusterTestServer.seedPort())
                .autoDetectCluster(false)
                .build())) {
            boolean redirected = false;
            for (int i = 0; i < GRAPHS && !redirected; i++) {
                try {
                    direct.graph(PREFIX + i).query("CREATE (:Person)");
                } catch (GraphException e) {
                    assertTrue(e.getCause() instanceof JedisMovedDataException, String.valueOf(e.getCause()));
                    redirected = true;
                }
            }
            assertTrue(redirected, "a plain connection to one node must be redirected for some graph");
        }
    }

    @Test
    public void pipelinesAndTransactionsStayOnTheGraphsNode() {
        for (int i = 0; i < GRAPHS; i++) {
            GraphContextGenerator graph = driver.graph(PREFIX + i);
            try (GraphContext context = graph.getContext()) {
                GraphPipeline pipeline = context.pipelined();
                pipeline.query("CREATE (:Person {id: 1})");
                pipeline.query("CREATE (:Person {id: 2})");
                pipeline.readOnlyQuery("MATCH (p:Person) RETURN count(p)");
                List<Object> results = pipeline.syncAndReturnAll();
                assertEquals(3, results.size());
                assertEquals(2L, (long)
                        ((ResultSet) results.get(2)).iterator().next().<Long>getValue(0));
            }
            try (GraphContext context = graph.getContext()) {
                GraphTransaction transaction = context.multi();
                transaction.query("CREATE (:Person {id: 3})");
                transaction.readOnlyQuery("MATCH (p:Person) RETURN count(p)");
                List<Object> results = transaction.exec();
                assertEquals(2, results.size());
                assertEquals(3L, (long)
                        ((ResultSet) results.get(1)).iterator().next().<Long>getValue(0));
            }
        }
    }

    @Test
    public void listGraphsCoversEveryPrimary() {
        for (int i = 0; i < GRAPHS; i++) {
            driver.graph(PREFIX + i).query("CREATE (:Person)");
        }
        List<String> listed = driver.listGraphs();
        for (int i = 0; i < GRAPHS; i++) {
            assertTrue(listed.contains(PREFIX + i), PREFIX + i + " missing from " + listed);
        }
        assertEquals(new HashSet<>(listed).size(), listed.size(), "no graph is listed twice");
    }

    @Test
    public void copyGraphWorksWithinOneSlot() {
        // A hash tag pins both names to one slot, which is what GRAPH.COPY needs in a cluster.
        GraphContextGenerator source = driver.graph("{cluster-it-copy}-a");
        try {
            source.query("CREATE (:Person {name: 'copied'})");
            source.copyGraph("{cluster-it-copy}-b");
            ResultSet read = driver.graph("{cluster-it-copy}-b").readOnlyQuery("MATCH (p:Person) RETURN p.name");
            assertEquals("copied", read.iterator().next().getValue(0));
        } finally {
            source.deleteGraph();
            driver.graph("{cluster-it-copy}-b").deleteGraph();
        }
    }

    @Test
    public void explainAndProfileAreRouted() {
        for (int i = 0; i < GRAPHS; i++) {
            GraphContextGenerator graph = driver.graph(PREFIX + i);
            graph.query("CREATE (:Person)");
            assertFalse(graph.explain("MATCH (p:Person) RETURN p").isEmpty());
            assertNotNull(graph.profile("MATCH (p:Person) RETURN p"));
        }
    }

    @Test
    public void configurationIsAppliedToEveryPrimary() {
        String original = driver.configGet("RESULTSET_SIZE");
        try {
            assertTrue(driver.configSet("RESULTSET_SIZE", 4321));
            for (String node : ClusterTestServer.nodes()) {
                HostAndPort address = HostAndPort.from(node);
                try (Jedis direct = new Jedis(address)) {
                    List<?> reply = (List<?>) direct.sendCommand(raw("GRAPH.CONFIG"), "GET", "RESULTSET_SIZE");
                    assertEquals("4321", String.valueOf(reply.get(1)), node);
                }
            }
        } finally {
            driver.configSet("RESULTSET_SIZE", original);
        }
    }

    @Test
    public void udfLibrariesAreLoadedOnEveryPrimary() {
        String script = "function add(a, b) { return a + b; }\nfalkor.register('add', add);\n";
        try {
            assertTrue(driver.udfLoad("cluster_it_lib", script, true));
            for (String node : ClusterTestServer.nodes()) {
                try (Jedis direct = new Jedis(HostAndPort.from(node))) {
                    Object reply = direct.sendCommand(raw("GRAPH.UDF"), "LIST");
                    assertTrue(String.valueOf(asStrings(reply)).contains("cluster_it_lib"), node);
                }
            }
            assertTrue(driver.udfDelete("cluster_it_lib"));
            for (String node : ClusterTestServer.nodes()) {
                try (Jedis direct = new Jedis(HostAndPort.from(node))) {
                    Object reply = direct.sendCommand(raw("GRAPH.UDF"), "LIST");
                    assertFalse(String.valueOf(asStrings(reply)).contains("cluster_it_lib"), node);
                }
            }
            assertTrue(driver.udfLoad("cluster_it_lib", script, true));
            assertTrue(driver.udfFlush());
            assertTrue(driver.udfList().isEmpty());
        } finally {
            driver.udfFlush();
        }
    }

    @Test
    public void aGraphInTheMiddleOfAMigrationIsFollowedThroughAsk() {
        // A real slot migration, stopped halfway: the graph has moved to the importing node, but the slot still
        // belongs to the node it is leaving, which answers ASK. Decoding the reply looks labels up, and those
        // lookups need ASKING on the importing node too.
        String graph = "{" + PREFIX + "migrating}";
        int slot = JedisClusterCRC16.getSlot(graph);
        for (int i = 0; i < GRAPHS; i++) {
            assertTrue(
                    JedisClusterCRC16.getSlot(PREFIX + i) != slot,
                    "the migrated slot must not move other tests' graphs");
        }
        // The primaries as the cluster reports them, so the target is told apart from the source by node id
        // whatever addresses FALKORDB_CLUSTER_NODES lists, and every primary is settled afterwards.
        List<Primary> primaries = primaries();
        Primary source = null;
        for (Primary primary : primaries) {
            if (primary.owns(slot)) {
                source = primary;
            }
        }
        assertNotNull(source, "no primary owns slot " + slot);
        Primary target = null;
        for (Primary primary : primaries) {
            if (!primary.id.equals(source.id)) {
                target = primary;
                break;
            }
        }
        assertNotNull(target, "the migration needs a second primary");
        try (Jedis owner = new Jedis(source.address)) {
            // The graph must be the slot's only key. The source refuses to give the slot away while it holds
            // another key in it, which would leave the cluster half migrated for the other tests.
            assertEquals(
                    0L,
                    owner.clusterCountKeysInSlot(slot),
                    "slot " + slot + " must be empty before this test migrates it");
        }

        try (Jedis from = new Jedis(source.address);
                Jedis to = new Jedis(target.address)) {
            boolean created = false;
            boolean migrated = false;
            Throwable failure = null;
            RuntimeException cleanupFailure = null;
            try {
                driver.graph(graph).query("CREATE (:Person {name:'a'})");
                created = true;
                to.clusterSetSlotImporting(slot, source.id);
                from.clusterSetSlotMigrating(slot, target.id);
                assertEquals("OK", from.migrate(target.address.getHost(), target.address.getPort(), graph, 0, 5000));
                migrated = true;

                GraphContextGenerator fresh = driver.graph(graph); // its own, empty cache
                Node node = (Node)
                        fresh.query("MATCH (n) RETURN n").iterator().next().getValue(0);
                assertEquals("Person", node.getLabel(0));
                assertEquals("a", node.getProperty("name").getValue());

                fresh.query("CREATE (:Person {name:'b'})");
                Long nodes = fresh.readOnlyQuery("MATCH (n) RETURN count(n)")
                        .iterator()
                        .next()
                        .getValue(0);
                assertEquals(2L, nodes.longValue());
            } catch (RuntimeException | Error e) {
                failure = e;
                throw e;
            } finally {
                // Leave a settled cluster for the other tests, however far the migration got. A failure here must
                // not hide the test's own: it is attached to it instead.
                try {
                    if (migrated) {
                        // the graph is on the target: give it the slot on every primary, the two involved first
                        to.clusterSetSlotNode(slot, target.id);
                        from.clusterSetSlotNode(slot, target.id);
                        for (Primary other : primaries) {
                            if (!other.id.equals(source.id) && !other.id.equals(target.id)) {
                                try (Jedis node = new Jedis(other.address)) {
                                    node.clusterSetSlotNode(slot, target.id);
                                }
                            }
                        }
                    } else {
                        // the graph never left the source: call the migration off
                        to.clusterSetSlotStable(slot);
                        from.clusterSetSlotStable(slot);
                    }
                    if (created) {
                        driver.graph(graph).deleteGraph();
                    }
                } catch (RuntimeException cleanup) {
                    if (failure == null) {
                        cleanupFailure = cleanup;
                    } else {
                        failure.addSuppressed(cleanup);
                    }
                }
            }
            if (cleanupFailure != null) {
                throw cleanupFailure;
            }
        }
    }

    /** A primary as {@code CLUSTER SLOTS} reports it, with the slot ranges it owns. */
    private static final class Primary {
        final String id;
        final HostAndPort address;
        final List<long[]> ranges = new ArrayList<>();

        Primary(String id, HostAndPort address) {
            this.id = id;
            this.address = address;
        }

        boolean owns(int slot) {
            for (long[] range : ranges) {
                if (slot >= range[0] && slot <= range[1]) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Every primary of the cluster, as the seed reports the topology. */
    private static List<Primary> primaries() {
        Map<String, Primary> byId = new LinkedHashMap<>();
        try (Jedis node = new Jedis(ClusterTestServer.seedHost(), ClusterTestServer.seedPort())) {
            for (Object range : node.clusterSlots()) {
                List<?> entry = (List<?>) range;
                List<?> owner = (List<?>) entry.get(2);
                String id = text(owner.get(2));
                Primary primary = byId.computeIfAbsent(
                        id, k -> new Primary(k, new HostAndPort(host(owner.get(0)), ((Long) owner.get(1)).intValue())));
                primary.ranges.add(new long[] {(Long) entry.get(0), (Long) entry.get(1)});
            }
        }
        return new ArrayList<>(byId.values());
    }

    /**
     * A primary's host as {@code CLUSTER SLOTS} reports it. A cluster that doesn't know a node's endpoint reports
     * it as null, empty or {@code ?}, and means the node that answered: the seed, as the driver reads it too.
     */
    private static String host(Object reply) {
        String host = reply == null ? "" : text(reply);
        return host.isEmpty() || "?".equals(host) ? ClusterTestServer.seedHost() : host;
    }

    private static String text(Object reply) {
        return reply instanceof byte[] ? SafeEncoder.encode((byte[]) reply) : String.valueOf(reply);
    }

    @Test
    public void rawConnectionReachesSomeNode() {
        try (Jedis connection = driver.getConnection()) {
            assertEquals("PONG", connection.ping());
        }
    }

    private static ProtocolCommand raw(String command) {
        return () -> command.getBytes(StandardCharsets.UTF_8);
    }

    private static List<String> asStrings(Object reply) {
        List<String> out = new ArrayList<>();
        if (reply instanceof List<?>) {
            for (Object item : (List<?>) reply) {
                out.addAll(asStrings(item));
            }
        } else if (reply instanceof byte[]) {
            out.add(new String((byte[]) reply, StandardCharsets.UTF_8));
        } else if (reply != null) {
            out.add(reply.toString());
        }
        return out;
    }
}
