package com.shobhit.Network_lab;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class Server {

    public static void main(String[] args) {

        String redisHost = System.getenv().getOrDefault("REDIS_HOST", "localhost");
        int redisPort = Integer.parseInt(System.getenv().getOrDefault("REDIS_CLIENT_PORT", "6379"));
        String snsTopicArn = System.getenv("SNS_TOPIC_ARN");
        String instanceId = UUID.randomUUID().toString().substring(0, 8);
        System.out.println("[Server] Instance ID: " + instanceId);

        RedisClientRegistry registry = new RedisClientRegistry(redisHost, redisPort);
        ChatRoom chatRoom = new ChatRoom(registry, snsTopicArn, instanceId);

        // Mesh v2 S3: transfer state lives in Redis, shared by all pods.
        TransferStore transferStore = new TransferStore(redisHost, redisPort);

        // D1: the dashboard's events feed (shared by all pods through Redis).
        DashboardEvents dashboardEvents = new DashboardEvents(redisHost, redisPort);

        // D1: peers and numbers for the dashboard page (read-only).
        DashboardData dashboardData = new DashboardData(redisHost, redisPort, registry);

        // Mesh v2 S4: the mesh page reads transfer state from Redis.
        // D1: the same WebSocket also feeds dashboard.html.
        MeshEventServer meshEventServer = new MeshEventServer(5001, transferStore, redisHost, redisPort,
                dashboardData, dashboardEvents);
        meshEventServer.start();

        MessageStore messageStore = new MessageStore();
        MessageDispatcher dispatcher = new MessageDispatcher(messageStore, chatRoom);
        ServerMetrics metrics = new ServerMetrics();

        PrometheusMetricsServer prometheusServer = null;
        try {
            prometheusServer = new PrometheusMetricsServer(9090, registry, chatRoom);
        } catch (IOException e) {
            System.err.println("[Prometheus] Failed to start: " + e.getMessage());
        }

        // Mesh v2 S3: events -> Redis, peer left, backup check, metrics.
        TransferTracker transferTracker = new TransferTracker(transferStore, registry, prometheusServer,
                dashboardEvents);
        transferTracker.startSweeper();

        EventBus eventBus = new EventBus();
        eventBus.subscribe(new MessageSubscriber(dispatcher));
        eventBus.subscribe(new ConsoleLoggerSubscriber());
        eventBus.subscribe(new MetricsSubscriber(metrics, prometheusServer));
        eventBus.subscribe(new FileStorageSubscriber());
        eventBus.subscribe(new DashboardSubscriber(dashboardEvents));

        final PrometheusMetricsServer finalPrometheusServer = prometheusServer;
        ExecutorService clientPool = Executors.newCachedThreadPool();

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\n[Server] Shutting down...");
            metrics.printStats();
            if (finalPrometheusServer != null) finalPrometheusServer.stop();
            try {
                meshEventServer.stop();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            registry.close();
            transferTracker.stop();
            dashboardEvents.close();
            dashboardData.close();
            clientPool.shutdown();
            try {
                if (!clientPool.awaitTermination(10, TimeUnit.SECONDS)) {
                    clientPool.shutdownNow();
                } else {
                    System.out.println("[Server] Clean shutdown.");
                }
            } catch (InterruptedException e) {
                clientPool.shutdownNow();
            }
        }));

        try (ServerSocket serverSocket = new ServerSocket(5000)) {

            System.out.println("Server started on port 5000");

            while (true) {
                Socket clientSocket = serverSocket.accept();
                System.out.println("New client: "
                        + clientSocket.getInetAddress()
                        + ":" + clientSocket.getPort());
                clientPool.submit(new ClientHandler(clientSocket, chatRoom, eventBus, transferTracker));
            }

        } catch (IOException e) {
            e.printStackTrace();
        }
    }
}