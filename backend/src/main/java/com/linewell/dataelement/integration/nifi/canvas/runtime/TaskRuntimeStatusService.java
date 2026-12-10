package com.linewell.dataelement.integration.nifi.canvas.runtime;

import com.linewell.dataelement.magic.runtime.route.RegisteredMagicFunctionInvoker;
import org.springframework.context.annotation.Lazy;

import com.linewell.dataelement.integration.nifi.canvas.nifi.NifiClient.RuntimeNode;
import com.linewell.dataelement.integration.nifi.canvas.nifi.NifiClient.NodeNotConfiguredException;
import com.linewell.dataelement.integration.nifi.canvas.nifi.NifiClient;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.io.IOException;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Demand-driven shared sampling. No task-table writes and no per-task remote requests. */
@Service
public class TaskRuntimeStatusService {
    private final NifiClient nifi;
    private final RegisteredMagicFunctionInvoker functions;
    private final Clock time;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Set<Subscriber> unconfigured = ConcurrentHashMap.newKeySet();
    private final Semaphore connections = new Semaphore(512);
    private final ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "nifi-runtime-clock"); t.setDaemon(true); return t; });
    private final ExecutorService readers = new ThreadPoolExecutor(2, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16), r -> { Thread t = new Thread(r, "nifi-runtime-reader"); t.setDaemon(true); return t; });
    private final ExecutorService writers = Executors.newVirtualThreadPerTaskExecutor();
    @org.springframework.beans.factory.annotation.Autowired
    public TaskRuntimeStatusService(NifiClient nifi, @Lazy RegisteredMagicFunctionInvoker functions) {
        this(nifi, functions, Clock.systemUTC());
    }
    TaskRuntimeStatusService(NifiClient nifi, RegisteredMagicFunctionInvoker functions, Clock time) {
        this.nifi = nifi; this.functions = functions;
        this.time = time;
        clock.scheduleWithFixedDelay(this::tick, 250, 250, TimeUnit.MILLISECONDS);
    }
    static final class Entry {
        volatile RuntimeNode node;
        final Set<Subscriber> subscribers = ConcurrentHashMap.newKeySet();
        volatile Map<String, Object> index;
        volatile long observedAt, attemptedAt, nextRead, lastAccess = System.currentTimeMillis(), generation, readyGeneration = -1;
        volatile String error = "";
        volatile String name = "", networkCode = "";
        int failures;
        final AtomicBoolean queued = new AtomicBoolean();
        Entry(RuntimeNode node) { this.node = node; }
    }
    final class Subscriber {
        final SseEmitter emitter = new SseEmitter(60000L);
        final AtomicBoolean writing = new AtomicBoolean();
        volatile Map<String, Object> pending;
        volatile ScheduledFuture<?> renewal;
        volatile ScheduledFuture<?> heartbeat;
        volatile boolean disconnected;
        List<Entry> sources;
        String defaultNodeId;
        Set<String> requestedIds;
        Subscriber(Entry entry) {
            this(List.of(entry), null);
        }
        Subscriber(List<Entry> sources, String defaultNodeId) {
            this.sources = sources;
            this.defaultNodeId = defaultNodeId;
            Runnable remove = () -> {
                boolean removed = unconfigured.remove(this);
                for (Entry entry : sources) removed |= entry.subscribers.remove(this);
                if (removed) connections.release();
                if (renewal != null) renewal.cancel(false);
                if (heartbeat != null) heartbeat.cancel(false);
            };
            emitter.onCompletion(remove); emitter.onTimeout(remove); emitter.onError(e -> remove.run());
        }
        void offer(Map<String, Object> event) {
            if (disconnected) return;
            pending = event;
            if (!writing.compareAndSet(false, true)) return;
            writers.submit(() -> {
                try {
                    Map<String, Object> next;
                    while ((next = pending) != null) { pending = null; emitter.send(SseEmitter.event().name("runtime").data(next)); }
                } catch (IOException e) {
                    // The servlet container finishes a failed socket and calls onError.
                    // Completing it again can try to flush an already unusable response.
                    disconnected = true; pending = null;
                } catch (Exception e) { disconnected = true; pending = null; emitter.completeWithError(e); }
                finally { writing.set(false); if (pending != null) offer(pending); }
            });
        }
    }
    private synchronized Entry current(String assignedNodeId) {
        RuntimeNode node = assignedNodeId == null || assignedNodeId.isBlank()
                ? nifi.resolveRuntimeNode() : nifi.resolveAssignedRuntimeNode(assignedNodeId);
        return currentNode(node);
    }
    private synchronized Entry currentNode(RuntimeNode node) {
        entries.entrySet().removeIf(e -> e.getValue().subscribers.isEmpty() && time.millis() - e.getValue().lastAccess > 60000);
        if (!entries.containsKey(node.tokenCacheKey()) && entries.size() >= 512) throw new IllegalStateException("实时状态节点繁忙，请稍后重试");
        Entry entry = entries.computeIfAbsent(node.tokenCacheKey(), key -> new Entry(node));
        if (!entry.node.equals(node)) { entry.node = node; entry.generation++; entry.nextRead = 0; }
        entry.lastAccess = time.millis();
        return entry;
    }
    private void refresh(Entry entry) {
      synchronized (entry) {
        long now = time.millis();
        if (now < entry.nextRead) return;
        long generation = entry.generation;
        try {
            Map<String, Object> index = functions.invoke("nifi_runtime_view_v1", Map.of("operation", "index", "input", Map.of("response", nifi.getRuntimeRootStatus(entry.node))));
            if (generation != entry.generation) return;
            entry.index = index; entry.readyGeneration = generation; entry.observedAt = time.millis(); entry.error = ""; entry.failures = 0;
            entry.nextRead = entry.observedAt + 2000;
        } catch (Exception e) {
            while ((e instanceof org.ssssssss.script.exception.MagicScriptException || e instanceof org.ssssssss.script.exception.MagicScriptRuntimeException) && e.getCause() instanceof Exception cause) e = cause;
            entry.failures++;
            int status = e instanceof com.linewell.dataelement.integration.nifi.canvas.nifi.NifiException n ? n.status()
                    : e instanceof org.springframework.web.client.HttpStatusCodeException h ? h.getStatusCode().value() : 0;
            entry.error = status == 401 || status == 403 ? "NiFi 认证或授权失败（HTTP " + status + "），请核对节点配置"
                    : status > 0 ? "NiFi 状态读取失败（HTTP " + status + "）"
                    : e instanceof IllegalStateException ? e.getMessage() : "NiFi 状态读取超时或连接失败，请检查节点网络";
            entry.nextRead = time.millis() + Math.min(30000L, 2000L << Math.min(4, entry.failures - 1));
        } finally { entry.attemptedAt = time.millis(); }
      }
    }
    private void tick() {
        try {
            long now = time.millis();
            for (Entry entry : entries.values()) {
                if (entry.subscribers.isEmpty()) continue;
                if (now >= entry.nextRead && entry.queued.compareAndSet(false, true)) {
                    try { readers.submit(() -> { try { refresh(entry); broadcast(entry); } finally { entry.queued.set(false); } }); }
                    catch (RejectedExecutionException e) { entry.queued.set(false); }
                }
                if (now / 15000 != (now - 250) / 15000) broadcast(entry);
            }
        } catch (Exception ignored) { /* One disconnected viewer must not terminate shared sampling. */ }
    }
    private void broadcast(Entry entry) {
        entry.subscribers.forEach(s -> s.offer(s.requestedIds != null ? aggregateEvent(s.sources, s.requestedIds)
                : s.defaultNodeId == null ? event(entry) : aggregateEvent(s.sources)));
    }
    private Map<String, Object> event(Entry entry) {
        // Invalidation metadata only: never send the root tree or another role's task IDs.
        return Map.of("revision", revision(entry), "fresh", fresh(entry), "observedAt", entry.observedAt,
                "checkedAt", entry.attemptedAt, "message", entry.error);
    }
    private String revision(Entry entry) { return (entry.index == null ? "unavailable" : entry.index.get("revision")) + (fresh(entry) ? ":ok" : ":unavailable"); }
    private boolean fresh(Entry entry) { return entry.index != null && entry.readyGeneration == entry.generation && entry.error.isEmpty() && time.millis() - entry.observedAt < 10000; }
    public Map<String, Object> snapshot() {
        return snapshotForNode(null);
    }
    public Map<String, Object> snapshotForNode(String assignedNodeId) {
        Entry entry = current(assignedNodeId); refresh(entry);
        return snapshot(entry);
    }
    private Map<String, Object> rawSnapshot(Entry entry) {
        Map<String, Object> result = new HashMap<>(event(entry));
        result.put("index", entry.index); result.put("nodeId", entry.node.id());
        return result;
    }
    private Map<String, Object> snapshot(Entry entry) {
        return functions.invoke("nifi_runtime_view_v1", Map.of("operation", "nodeView", "input", Map.of("node", rawSnapshot(entry))));
    }

    private List<Entry> samplingEntries() {
        return samplingEntries(null);
    }
    private List<Entry> samplingEntries(Set<String> nodeIds) {
        return samplingEntries(nodeIds, false);
    }
    private List<Entry> samplingEntries(Set<String> nodeIds, boolean includeDefault) {
        var configurations = nifi.samplingConfigurations();
        var result = new ArrayList<Entry>();
        for (var row : configurations) {
            if (nodeIds != null && !nodeIds.contains(Objects.toString(row.get("tid"), ""))
                    && !(includeDefault && row == configurations.getFirst())) continue;
            RuntimeNode node = nifi.runtimeNode(row);
            Entry entry = currentNode(node);
            entry.name = Objects.toString(row.get("node_name"), node.code());
            entry.networkCode = Objects.toString(row.get("network_code"), "");
            entry.lastAccess = time.millis();
            result.add(entry);
        }
        return result;
    }

    private CompletableFuture<Void> scheduleRead(Entry entry) {
        if (time.millis() < entry.nextRead || !entry.queued.compareAndSet(false, true))
            return CompletableFuture.completedFuture(null);
        var done = new CompletableFuture<Void>();
        try {
            readers.submit(() -> {
                RuntimeException failure = null;
                try { refresh(entry); broadcast(entry); }
                catch (RuntimeException unavailable) { failure = unavailable; }
                finally { entry.queued.set(false); }
                // Completion continuations may invalidate and request a new sample immediately.
                // Release the shared read slot before publishing either completion result.
                if (failure == null) done.complete(null); else done.completeExceptionally(failure);
            });
        } catch (RejectedExecutionException busy) { entry.queued.set(false); done.complete(null); }
        return done;
    }

    private Map<String, Object> aggregateEvent(List<Entry> sources) {
        return aggregateEvent(sources, null);
    }
    private Map<String, Object> aggregateEvent(List<Entry> sources, Set<String> requestedIds) {
        var nodes = new ArrayList<Map<String, Object>>();
        for (Entry entry : sources) {
            var node = new HashMap<String, Object>(event(entry));
            node.put("nodeId", entry.node.id()); nodes.add(node);
        }
        var input = new HashMap<String, Object>();
        input.put("nodes", nodes); input.put("requestedIds", requestedIds);
        return functions.invoke("nifi_runtime_view_v1", Map.of("operation", "event", "input", input));
    }

    /** Read each configured node once, with a bounded first-response wait and shared backoff. */
    public Map<String, Object> snapshotAll() {
        return snapshotForNodes(null);
    }

    /** Bounded wait for an authenticated caller sharing the same sampling/cache machinery. */
    public Map<String, Object> snapshotAll(long waitMillis) {
        if (waitMillis < 1 || waitMillis > 6000) throw new IllegalArgumentException("状态等待时间须在1至6000毫秒之间");
        return snapshotForNodes(null, false, waitMillis);
    }
    public Map<String, Object> snapshotForNodes(Set<String> nodeIds) {
        return snapshotForNodes(nodeIds, false);
    }
    public Map<String, Object> snapshotForNodes(Set<String> nodeIds, boolean includeDefault) {
        return snapshotForNodes(nodeIds, includeDefault, 1200);
    }
    private Map<String, Object> snapshotForNodes(Set<String> nodeIds, boolean includeDefault, long waitMillis) {
        List<Entry> sources = samplingEntries(nodeIds, includeDefault);
        CompletableFuture<?>[] pending = sources.stream().map(this::scheduleRead).toArray(CompletableFuture[]::new);
        try { CompletableFuture.allOf(pending).get(waitMillis, TimeUnit.MILLISECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        catch (ExecutionException | TimeoutException ignored) { /* Slow nodes complete independently. */ }
        var nodes = new ArrayList<Map<String, Object>>();
        for (Entry entry : sources) {
            var node = rawSnapshot(entry);
            node.put("nodeName", entry.name); node.put("networkCode", entry.networkCode);
            node.put("nodeUrl", entry.node.baseUrl());
            boolean watchable = true;
            try { entry.node.requireValidConnection(); } catch (RuntimeException invalid) { watchable = false; }
            node.put("watchable", watchable); nodes.add(node);
        }
        var input = new HashMap<String, Object>();
        input.put("nodes", nodes); input.put("requestedIds", nodeIds);
        return functions.invoke("nifi_runtime_view_v1", Map.of("operation", "fleet", "input", input));
    }

    /** Only sample the workspace's explicitly selected nodes. Missing bindings stay unavailable. */
    public SseEmitter subscribeForNodes(Set<String> nodeIds) {
        var sources = samplingEntries(nodeIds);
        if (!connections.tryAcquire()) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "实时状态连接繁忙，请稍后重试");
        var subscriber = new Subscriber(sources, "scoped");
        subscriber.requestedIds = Set.copyOf(nodeIds);
        sources.forEach(e -> e.subscribers.add(subscriber));
        if (sources.isEmpty()) unconfigured.add(subscriber);
        subscriber.heartbeat = clock.scheduleAtFixedRate(() -> subscriber.offer(aggregateEvent(sources, nodeIds)), 15, 15, TimeUnit.SECONDS);
        subscriber.offer(aggregateEvent(sources, nodeIds));
        subscriber.renewal = clock.schedule(subscriber.emitter::complete, 55, TimeUnit.SECONDS);
        return subscriber.emitter;
    }

    public SseEmitter subscribeAll() {
        var sources = samplingEntries();
        if (sources.isEmpty()) {
            Entry empty = new Entry(null);
            empty.error = Objects.toString(aggregateEvent(List.of()).get("message"), "");
            sources = List.of(empty);
        }
        if (!connections.tryAcquire()) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "实时状态连接繁忙，请稍后重试");
        String defaultId = sources.getFirst().node == null ? null : sources.getFirst().node.id();
        var subscriber = new Subscriber(sources, defaultId);
        sources.forEach(e -> e.subscribers.add(subscriber));
        if (defaultId == null) {
            unconfigured.add(subscriber);
            subscriber.heartbeat = clock.scheduleAtFixedRate(() -> subscriber.offer(event(subscriber.sources.getFirst())), 15, 15, TimeUnit.SECONDS);
            subscriber.offer(event(sources.getFirst()));
        } else subscriber.offer(aggregateEvent(sources));
        subscriber.renewal = clock.schedule(subscriber.emitter::complete, 55, TimeUnit.SECONDS);
        return subscriber.emitter;
    }
    public SseEmitter subscribe() {
        Entry entry;
        boolean configured = true;
        try {
            entry = current(null);
        } catch (NodeNotConfiguredException missing) {
            // Missing configuration is a normal first-install state. Keep the SSE
            // contract so MVC does not attempt to serialize a JSON error as a stream.
            entry = new Entry(null);
            entry.error = missing.getMessage();
            configured = false;
        }
        if (!connections.tryAcquire()) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "实时状态连接繁忙，请稍后重试");
        Subscriber subscriber = new Subscriber(entry); entry.subscribers.add(subscriber);
        if (!configured) {
            unconfigured.add(subscriber);
            Map<String, Object> unavailable = event(entry);
            subscriber.heartbeat = clock.scheduleAtFixedRate(() -> subscriber.offer(unavailable), 15, 15, TimeUnit.SECONDS);
        }
        // Finish normally before MVC's fallback timeout, then authenticate the renewal.
        subscriber.renewal = clock.schedule(subscriber.emitter::complete, 55, TimeUnit.SECONDS);
        subscriber.offer(event(entry));
        return subscriber.emitter;
    }
    public void invalidateTenant() {
        // Retain the established Magic callback name; this instance has one workspace.
        entries.values().forEach(e->{e.generation++;e.nextRead=0;});
    }
    @PreDestroy public void close() { entries.values().forEach(e -> e.subscribers.forEach(s -> s.emitter.complete())); unconfigured.forEach(s -> s.emitter.complete()); clock.shutdownNow(); readers.shutdownNow(); writers.shutdownNow(); }
}
