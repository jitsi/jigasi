/*
 * Copyright @ 2026 - present, 8x8 Inc
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jitsi.jigasi.visitor;

import static org.junit.jupiter.api.Assertions.*;

import java.io.*;
import java.lang.management.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

import org.jitsi.jigasi.*;
import org.jitsi.service.configuration.*;
import org.junit.jupiter.api.*;

/**
 * Tests {@link WebsocketClient} against a local server: it keeps a bounded number of threads while it retries a
 * failing visitors queue, it stops retrying after {@link WebsocketClient#disconnect()}, and it reads the frames the
 * server sends.
 */
public class WebsocketClientTest
{
    private static final String KEY_ID = "jitsi/test-key";

    private static final String ROOM = "room1@conference.example.com";

    private static Path keyFile;

    private ServerSocket server;

    private Thread acceptThread;

    private final AtomicInteger accepted = new AtomicInteger();

    /**
     * Handles each accepted connection. By default it closes the connection at once, so that the websocket upgrade
     * fails.
     */
    private volatile Consumer<Socket> connectionHandler = socket -> {};

    @BeforeAll
    public static void setUp()
        throws Exception
    {
        // CallContext reads this from the configuration service when it is not set yet.
        Field overrides = CallContext.class.getDeclaredField("boshHostsOverrides");
        overrides.setAccessible(true);
        overrides.set(null, new HashMap<String, String>());

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keyFile = Files.createTempFile("visitors-queue-test", ".pem");
        Files.writeString(keyFile, "-----BEGIN PRIVATE KEY-----\n"
            + Base64.getMimeEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded())
            + "\n-----END PRIVATE KEY-----\n");

        Map<String, String> properties = Map.of(
            WebsocketClient.P_NAME_VISITORS_QUEUE_SERVICE_PRIVATE_KEY_PATH, keyFile.toString(),
            WebsocketClient.P_NAME_VISITORS_QUEUE_SERVICE_PRIVATE_KEY_ID, KEY_ID);
        setConfigurationService(configurationService(properties));
    }

    @AfterAll
    public static void tearDown()
        throws Exception
    {
        setConfigurationService(null);
        Files.deleteIfExists(keyFile);
    }

    private static void setConfigurationService(ConfigurationService service)
        throws Exception
    {
        Field field = JigasiBundleActivator.class.getDeclaredField("configService");
        field.setAccessible(true);
        field.set(null, service);
    }

    /**
     * A configuration service that knows only the given string properties and returns the default for anything else.
     */
    private static ConfigurationService configurationService(Map<String, String> properties)
    {
        return (ConfigurationService)java.lang.reflect.Proxy.newProxyInstance(
            WebsocketClientTest.class.getClassLoader(),
            new Class<?>[] { ConfigurationService.class },
            (proxy, method, args) -> {
                Object value = args != null && args.length > 0 ? properties.get(String.valueOf(args[0])) : null;
                if (value != null && method.getReturnType() == String.class)
                {
                    return value;
                }
                if (args != null && args.length == 2 && method.getName().startsWith("get"))
                {
                    return args[1];
                }
                Class<?> type = method.getReturnType();
                if (type == boolean.class)
                {
                    return false;
                }
                if (type == int.class || type == long.class)
                {
                    return type == int.class ? (Object)0 : (Object)0L;
                }
                return null;
            });
    }

    @BeforeEach
    public void startServer()
        throws IOException
    {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        acceptThread = new Thread(() -> {
            while (!server.isClosed())
            {
                try (Socket socket = server.accept())
                {
                    accepted.incrementAndGet();
                    connectionHandler.accept(socket);
                }
                catch (IOException e)
                {
                    // server closed
                }
            }
        }, "visitors-queue-test-server");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    @AfterEach
    public void stopServer()
        throws Exception
    {
        server.close();
        acceptThread.join(5000);
    }

    private WebsocketClient newClient()
        throws Exception
    {
        CallContext callContext = new CallContext(this);
        callContext.setRoomName(ROOM);

        WebsocketClient client = new WebsocketClient(
            null, "ws://127.0.0.1:" + server.getLocalPort() + "/visitor/websocket", callContext);
        client.reconnectBaseDelayMs = 10;
        return client;
    }

    private static void waitFor(BooleanSupplier condition, long timeoutMs)
        throws InterruptedException
    {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline)
        {
            Thread.sleep(20);
        }
    }

    @Test
    public void testRetriesDoNotLeakThreads()
        throws Exception
    {
        // The first client starts the shared jetty client and its thread pool.
        WebsocketClient warmUp = newClient();
        warmUp.connect();
        waitFor(() -> accepted.get() >= 2, 10000);
        warmUp.disconnect();
        Thread.sleep(500);

        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        int threadsBefore = threads.getThreadCount();
        int acceptedBefore = accepted.get();

        WebsocketClient client = newClient();
        client.connect();
        waitFor(() -> accepted.get() - acceptedBefore >= 20, 30000);
        int attempts = accepted.get() - acceptedBefore;
        int threadsAfter = threads.getThreadCount();
        client.disconnect();

        assertTrue(attempts >= 20, "only " + attempts + " connection attempts");
        // A jetty client per attempt starts several threads, so 20 attempts would add far more than this.
        assertTrue(threadsAfter - threadsBefore < 10,
            "threads grew from " + threadsBefore + " to " + threadsAfter + " over " + attempts + " attempts");
    }

    @Test
    public void testNoReconnectAfterDisconnect()
        throws Exception
    {
        WebsocketClient client = newClient();
        client.connect();
        waitFor(() -> accepted.get() >= 5, 10000);
        assertTrue(accepted.get() >= 5, "client did not retry");

        client.disconnect();
        // let an attempt already in progress finish
        Thread.sleep(500);
        int acceptedAtDisconnect = accepted.get();

        Thread.sleep(2000);

        assertEquals(acceptedAtDisconnect, accepted.get(), "client kept connecting after disconnect");
    }

    /**
     * Makes the server accept the websocket, answer the STOMP CONNECT with CONNECTED, and then send the given frame,
     * if any, after the client subscribes. Every text frame from the client goes to the given queue.
     */
    private void serveStomp(BlockingQueue<String> received, String afterSubscribe)
    {
        connectionHandler = socket -> {
            try
            {
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                acceptUpgrade(in, out);

                received.add(readTextFrame(in));
                writeTextFrame(out, "CONNECTED\nversion:1.2\nheart-beat:0,0\n\n\u0000");
                received.add(readTextFrame(in));

                if (afterSubscribe != null)
                {
                    writeTextFrame(out, afterSubscribe);
                }

                // keep the connection open until the client closes it
                while (in.read() != -1)
                {
                    // discard
                }
            }
            catch (IOException e)
            {
                // the client closed the connection
            }
        };
    }

    /**
     * Returns a STOMP MESSAGE frame that says the conference is live.
     */
    private static String liveMessage(long randomDelayMs)
    {
        return "MESSAGE\ndestination:/secured/conference/visitor/topic." + ROOM + "\n\n"
            + "{\"status\":\"live\",\"randomDelayMs\":" + randomDelayMs + "}\u0000";
    }

    private CallContext newCallContext()
        throws Exception
    {
        CallContext callContext = new CallContext(this);
        callContext.setRoomName(ROOM);
        return callContext;
    }

    /**
     * Returns a client that counts its joins of the conference instead of joining, and always waits for the whole
     * random delay.
     */
    private WebsocketClient newJoinCountingClient(CallContext callContext, AtomicInteger joins)
    {

        WebsocketClient client = new WebsocketClient(
            null, "ws://127.0.0.1:" + server.getLocalPort() + "/visitor/websocket", callContext)
        {
            @Override
            void joinConference()
            {
                joins.incrementAndGet();
            }
        };
        client.reconnectBaseDelayMs = 10;
        client.random = () -> 1.0;
        return client;
    }

    @Test
    public void testSubscribesAfterConnected()
        throws Exception
    {
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        serveStomp(received, null);

        WebsocketClient client = newClient();
        client.connect();

        String connect = received.poll(10, TimeUnit.SECONDS);
        assertNotNull(connect, "no STOMP CONNECT");
        assertTrue(connect.startsWith("CONNECT\n"), connect);

        // the client sends SUBSCRIBE only after it reads CONNECTED
        String subscribe = received.poll(10, TimeUnit.SECONDS);
        client.disconnect();

        assertNotNull(subscribe, "no STOMP SUBSCRIBE: the client did not read CONNECTED");
        assertTrue(subscribe.startsWith("SUBSCRIBE\n"), subscribe);
        assertTrue(subscribe.contains("/secured/conference/visitor/topic." + ROOM), subscribe);
        assertEquals(1, accepted.get(), "client reconnected");
    }

    @Test
    public void testJoinsWhenLive()
        throws Exception
    {
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        serveStomp(received, liveMessage(200));

        AtomicInteger joins = new AtomicInteger();
        WebsocketClient client = newJoinCountingClient(newCallContext(), joins);
        client.connect();

        waitFor(() -> joins.get() > 0, 10000);

        assertEquals(1, joins.get(), "client did not join the conference when it went live");
        assertEquals(1, accepted.get(), "client reconnected");
    }

    @Test
    public void testNoJoinAfterDisconnect()
        throws Exception
    {
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        serveStomp(received, liveMessage(1000));

        AtomicInteger joins = new AtomicInteger();
        CallContext callContext = newCallContext();
        WebsocketClient client = newJoinCountingClient(callContext, joins);
        client.connect();

        // the client marks the call as a visitor when it reads the live message, then waits a second to join
        waitFor(callContext::isRequestVisitor, 10000);
        assertTrue(callContext.isRequestVisitor(), "client did not read the live message");

        client.disconnect();
        Thread.sleep(1500);

        assertEquals(0, joins.get(), "client joined the conference after disconnect");
    }

    /**
     * Reads the HTTP upgrade request and answers it with 101.
     */
    private static void acceptUpgrade(InputStream in, OutputStream out)
        throws IOException
    {
        String key = null;
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = in.read()) != -1)
        {
            if (c == '\n')
            {
                String header = line.toString().trim();
                if (header.isEmpty())
                {
                    break;
                }
                if (header.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:"))
                {
                    key = header.substring(header.indexOf(':') + 1).trim();
                }
                line.setLength(0);
            }
            else
            {
                line.append((char)c);
            }
        }

        String accept;
        try
        {
            accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(
                (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
        }
        catch (NoSuchAlgorithmException e)
        {
            throw new IOException(e);
        }

        out.write(("HTTP/1.1 101 Switching Protocols\r\n"
            + "Upgrade: websocket\r\n"
            + "Connection: Upgrade\r\n"
            + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    /**
     * Reads one masked text frame sent by the client.
     */
    private static String readTextFrame(InputStream in)
        throws IOException
    {
        DataInputStream data = new DataInputStream(in);
        int opcode = data.readUnsignedByte() & 0x0f;
        int second = data.readUnsignedByte();
        long length = second & 0x7f;
        if (length == 126)
        {
            length = data.readUnsignedShort();
        }
        else if (length == 127)
        {
            length = data.readLong();
        }

        byte[] mask = new byte[4];
        if ((second & 0x80) != 0)
        {
            data.readFully(mask);
        }

        byte[] payload = new byte[(int)length];
        data.readFully(payload);
        for (int i = 0; i < payload.length; i++)
        {
            payload[i] ^= mask[i % 4];
        }

        if (opcode != 1)
        {
            throw new IOException("expected a text frame, got opcode " + opcode);
        }

        return new String(payload, StandardCharsets.UTF_8);
    }

    /**
     * Writes one unmasked text frame, as a server does.
     */
    private static void writeTextFrame(OutputStream out, String text)
        throws IOException
    {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        out.write(0x81);
        out.write(payload.length);
        out.write(payload);
        out.flush();
    }
}
