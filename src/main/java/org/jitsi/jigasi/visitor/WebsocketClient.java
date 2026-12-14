/*
 * Jigasi, the JItsi GAteway to SIP.
 *
 * Copyright @ 2018 - present 8x8, Inc.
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

import org.bouncycastle.util.io.pem.*;
import org.eclipse.jetty.client.*;
import org.eclipse.jetty.util.thread.*;
import org.eclipse.jetty.websocket.client.*;
import org.eclipse.jetty.websocket.api.*;
import org.jitsi.jigasi.*;
import org.jitsi.jigasi.util.*;
import org.jitsi.utils.concurrent.*;
import org.jitsi.utils.logging2.*;
import org.json.simple.*;
import org.json.simple.parser.*;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

import static org.jitsi.jigasi.visitor.StompUtils.*;

/**
 * The websocket client to connect to the visitors queue.
 * It implements the necessary parts to use STOMP (https://stomp.github.io/stomp-specification-1.2.html).
 */
public class WebsocketClient
{
    /**
     * The logger.
     */
    private final Logger logger;

    /**
     * The name of the property of the private key we use for jwt token to connect to visitors queue service.
     */
    public static final String P_NAME_VISITORS_QUEUE_SERVICE_PRIVATE_KEY_PATH
            = "org.jitsi.jigasi.VISITOR_QUEUE_SERVICE_PRIVATE_KEY_PATH";

    /**
     * The name of the property which holds the key id (kid) we use for jwt to connect to visitors queue service.
     */
    public static final String P_NAME_VISITORS_QUEUE_SERVICE_PRIVATE_KEY_ID
            = "org.jitsi.jigasi.VISITOR_QUEUE_SERVICE_PRIVATE_KEY_ID";

    /**
     * The upper bound of the random delay before the first reconnect, in ms. Each failed attempt doubles it, up to
     * {@link #MAX_RECONNECT_DELAY_MS}.
     */
    private static final long RECONNECT_BASE_DELAY_MS = 5000;

    /**
     * The upper bound of the random delay before a reconnect, in ms.
     */
    private static final long MAX_RECONNECT_DELAY_MS = 60000;

    /**
     * The thread pool for heartbeat of the sockets.
     */
    private static final ScheduledExecutorService heartbeatThreadPool = Executors.newScheduledThreadPool(
            1, new CustomizableThreadFactory("stomp-heartbeat-client-thread-", true));

    /**
     * A timer which will be used to schedule reconnects and the connection to conference after going live.
     */
    private static final Timer connectTimer = new Timer("visitors-queue-connect-timer", true);

    /**
     * The jetty client that every instance uses to connect. A jetty client starts its own thread pool, so it is
     * created once and never stopped, rather than once per connection attempt.
     */
    private static WebSocketClient sharedClient;

    /**
     * The call context used to for the current conference.
     */
    private final CallContext callContext;

    /**
     * The service URL to use to connect to for visitor queue.
     */
    private final String serviceUrl;

    /**
     * The parent conference.
     */
    private final JvbConference conference;

    /**
     * The current connection attempt, or null. Events from any other attempt are ignored.
     */
    private Connection connection;

    /**
     * The last time we saw a message from the server. It should be sending us pings every 15 seconds or so.
     */
    private volatile long lastServerActivity;

    /**
     * The outgoing heartbeat sent to server interval in ms.
     */
    private long heartbeatOutgoing = 15000;

    /**
     * The incoming heartbeat sent to server interval in ms.
     */
    private long heartbeatIncoming = 15000;

    /**
     * The tasks for sending heartbeats, used to cancel the pinger.
     */
    private ScheduledFuture<?> pinger;

    /**
     * The tasks for checking of received heartbeats, used to cancel the ponger.
     */
    private ScheduledFuture<?> ponger;

    private final JSONParser jsonParser = new JSONParser();

    /**
     * Set by {@link #disconnect()}. Once set, this instance never connects again.
     */
    private boolean stopped = false;

    /**
     * The scheduled reconnect, if any. Only one reconnect is pending at a time.
     */
    private TimerTask reconnectTask;

    /**
     * The scheduled join of the conference after it went live, if any.
     */
    private TimerTask joinTask;

    /**
     * The number of reconnects since the last successful STOMP connect, used for the reconnect backoff.
     */
    private int failedAttempts = 0;

    /**
     * The upper bound of the random delay before the first reconnect, in ms. Tests lower it.
     */
    long reconnectBaseDelayMs = RECONNECT_BASE_DELAY_MS;

    /**
     * The source of the random delays, between 0 and 1. Tests replace it.
     */
    DoubleSupplier random = Math::random;

    public WebsocketClient(JvbConference conference, String serviceUrl, CallContext callContext)
    {
        this.conference = conference;
        this.serviceUrl = serviceUrl;
        this.callContext = callContext;
        this.logger = callContext.getLogger().createChildLogger(WebsocketClient.class.getName());
    }

    /**
     * Returns the shared jetty client, and creates and starts it on first use.
     * @return the started shared client.
     * @throws Exception if the client cannot be started.
     */
    private static synchronized WebSocketClient getSharedClient()
        throws Exception
    {
        if (sharedClient == null)
        {
            QueuedThreadPool threadPool = new QueuedThreadPool();
            threadPool.setName("visitors-queue-ws");
            threadPool.setDaemon(true);

            HttpClient httpClient = new HttpClient();
            httpClient.setExecutor(threadPool);
            httpClient.setScheduler(new ScheduledExecutorScheduler("visitors-queue-ws-scheduler", true));

            WebSocketClient client = new WebSocketClient(httpClient);
            client.start();

            sharedClient = client;
        }

        return sharedClient;
    }

    /**
     * Connects to the service. Does not block: a failed attempt schedules a reconnect.
     */
    public void connect()
    {
        Connection conn;
        synchronized (this)
        {
            if (stopped)
            {
                return;
            }

            closeConnection();

            conn = new Connection(this);
            this.connection = conn;
        }

        try
        {
            getSharedClient().connect(conn, new URI(this.serviceUrl)).whenComplete((session, error) -> {
                if (error != null)
                {
                    onConnectionFailed(conn, "connect failed: " + error);
                }
            });
        }
        catch (Exception e)
        {
            logger.error("Error starting websocket client", e);

            onConnectionFailed(conn, "connect failed: " + e);
        }
    }

    /**
     * Disconnects from the service for good: closes the connection, stops the heartbeats and cancels any pending
     * reconnect or join of the conference.
     */
    public synchronized void disconnect()
    {
        stopped = true;

        cancelReconnect();
        cancelJoin();
        closeConnection();
    }

    /**
     * Closes the current connection, if any, and stops the heartbeats. Events of the closed connection are ignored
     * from now on.
     */
    private synchronized void closeConnection()
    {
        if (this.pinger != null)
        {
            this.pinger.cancel(false);
            this.pinger = null;
        }
        if (this.ponger != null)
        {
            this.ponger.cancel(false);
            this.ponger = null;
        }

        Connection conn = this.connection;
        this.connection = null;

        if (conn != null)
        {
            conn.close();
        }
    }

    /**
     * Cancels the pending reconnect, if any.
     */
    private synchronized void cancelReconnect()
    {
        if (this.reconnectTask != null)
        {
            this.reconnectTask.cancel();
            this.reconnectTask = null;
        }
    }

    /**
     * Cancels the pending join of the conference, if any.
     */
    private synchronized void cancelJoin()
    {
        if (this.joinTask != null)
        {
            this.joinTask.cancel();
            this.joinTask = null;
        }
    }

    /**
     * Returns the session of the current connection, or null when there is none or it is not open yet.
     */
    private synchronized Session getSession()
    {
        return this.connection != null ? this.connection.session : null;
    }

    /**
     * Called when a connection attempt fails, or an open connection fails or is closed. Schedules a reconnect, once
     * per attempt: later events of the same attempt, and events of an attempt that is no longer current, are ignored.
     * @param conn the connection.
     * @param what what happened, for the log.
     */
    private synchronized void onConnectionFailed(Connection conn, String what)
    {
        if (stopped || conn != this.connection)
        {
            return;
        }

        logger.error("Visitors queue websocket " + what);

        reconnect();
    }

    private synchronized void onConnectionOpen(Connection conn, Session session)
    {
        if (stopped || conn != this.connection)
        {
            // disconnected or replaced while this connect was in progress
            session.close();
            return;
        }

        conn.session = session;

        sendConnect(session);
    }

    /**
     * Sends Stomp connect message over the websocket. Includes the jwt to authorize us.
     */
    private void sendConnect(Session session)
    {
        String privateKeyFilePath = JigasiBundleActivator.getConfigurationService()
            .getString(P_NAME_VISITORS_QUEUE_SERVICE_PRIVATE_KEY_PATH);
        String privateKeyId = JigasiBundleActivator.getConfigurationService()
            .getString(P_NAME_VISITORS_QUEUE_SERVICE_PRIVATE_KEY_ID);

        String token;
        try (
                PemReader pemReader = new PemReader(new InputStreamReader(new FileInputStream(privateKeyFilePath)))
        )
        {
            PemObject pemObject = pemReader.readPemObject();
            token = Util.generateAsapToken(Base64.getEncoder().encodeToString(pemObject.getContent()),
                privateKeyId, "jitsi", "jitsi");
        }
        catch (Exception e)
        {
            logger.error("Error generating token", e);
            this.disconnect();

            return;
        }

        session.sendText(buildConnectMessage(token, this.heartbeatOutgoing, this.heartbeatIncoming), Callback.NOOP);
    }

    /**
     * Receives data over the websocket.
     * @param message the message that is received.
     */
    private void onText(String message)
    {
        lastServerActivity = System.currentTimeMillis();

        String[] splitMessage = message.split(NEW_LINE);

        if (splitMessage.length == 0)
        {
            // this is a ping from server.
            return;
        }

        String command = splitMessage[0];

        int cursor = 1;
        for (int i = cursor; i < splitMessage.length; i++)
        {
            // empty line
            if (splitMessage[i].equals(EMPTY_LINE))
            {
                // this is where the body starts
                cursor = i;
                break;
            }
            else
            {
                String[] header = splitMessage[i].split(DELIMITER);

                if (header[0].equals("heart-beat"))
                {
                    processHeartbeat(header[1]);
                }
            }
        }

        StringBuilder bodyBuffer = new StringBuilder();

        for (int i = cursor; i < splitMessage.length; i++)
        {
            bodyBuffer.append(splitMessage[i]);
        }

        handleCommand(command, bodyBuffer.toString());
    }

    /**
     * Process the header about heartbeat coming from server on CONNECTED command, gets the max as per spec
     * between local default values and remote settings.
     * @param value the header value.
     */
    private void processHeartbeat(String value)
    {
        String[] splitMessage = value.trim().split(",");

        if (splitMessage.length > 2)
        {
            return;
        }

        long sx = Long.parseLong(splitMessage[0]);
        long sy = Long.parseLong(splitMessage[1]);

        if (sy == 0)
        {
            this.heartbeatOutgoing = 0;
        }
        else
        {
            this.heartbeatOutgoing = Math.max(this.heartbeatOutgoing, sy);
        }

        if (sx == 0)
        {
            this.heartbeatIncoming = 0;
        }
        else
        {
            this.heartbeatIncoming = Math.max(this.heartbeatIncoming, sx);
        }
    }

    /**
     * Starts the executions of sending pings and checking for received pings from server.
     */
    private synchronized void setupHeartbeat()
    {
        Connection conn = this.connection;
        if (conn == null)
        {
            return;
        }

        if (this.heartbeatOutgoing > 0)
        {
            this.pinger = heartbeatThreadPool.scheduleAtFixedRate(() -> {
                Session session = conn.session;
                if (session == null || !session.isOpen())
                {
                    return;
                }

                // a buffer is consumed when sent, so send a copy of the shared one
                session.sendBinary(PING_BODY.duplicate(), Callback.from(
                    () -> {},
                    cause -> logger.error("Error pinging websocket", cause)));
            }, this.heartbeatOutgoing, this.heartbeatOutgoing, TimeUnit.MILLISECONDS);

        }

        if (this.heartbeatIncoming > 0)
        {
            this.ponger = heartbeatThreadPool.scheduleAtFixedRate(() -> {
                // wait twice the interval to be tolerant of timing inaccuracies
                if (System.currentTimeMillis() - lastServerActivity > this.heartbeatIncoming * 2)
                {
                    onConnectionFailed(conn, "heartbeat incoming time out");
                }
            }, this.heartbeatIncoming, this.heartbeatIncoming, TimeUnit.MILLISECONDS);
        }
    }

    private void handleCommand(String command, String body)
    {
        if (command.equals("CONNECTED"))
        {
            synchronized (this)
            {
                failedAttempts = 0;
            }

            setupHeartbeat();

            Session session = getSession();
            if (session != null)
            {
                session.sendText(
                    buildSubscribeMessage("/secured/conference/visitor/topic."
                            + this.callContext.getRoomJid().toString()), Callback.NOOP);
            }
        }
        else if (command.equals("MESSAGE"))
        {
            try
            {
                Object o = jsonParser.parse(body.replace(END, ""));

                if (o instanceof JSONObject)
                {
                    JSONObject obj = (JSONObject)o;
                    if (obj.get("status").equals("live"))
                    {
                        onLive((Long)obj.get("randomDelayMs"));
                    }
                }
            }
            catch (Exception e)
            {
                logger.error("Error parsing payload:" + body, e);
            }
        }
        else if (command.equals("ERROR"))
        {
            // the server closes the connection after an error, which schedules a reconnect
            logger.error("Visitors queue error: " + body.replace(END, ""));
        }
        else
        {
            logger.warn("Unknown command: " + command);
        }
    }

    /**
     * The conference is live: disconnects and joins the conference as a visitor after a random delay, so that the
     * waiting participants do not all join at once.
     * @param maxDelayMs the upper bound of the delay, in ms.
     */
    private synchronized void onLive(Long maxDelayMs)
    {
        if (stopped)
        {
            // the call ended while this message was being handled
            return;
        }

        logger.info("Conference is live now.");

        this.callContext.setRequestVisitor(true);

        disconnect();

        joinTask = new TimerTask()
        {
            @Override
            public void run()
            {
                // an exception would stop the shared timer, and with it every reconnect
                try
                {
                    joinConference();
                }
                catch (Throwable t)
                {
                    logger.error("Error joining the conference", t);
                }
            }
        };
        connectTimer.schedule(joinTask, maxDelayMs != null ? (long)(random.getAsDouble() * maxDelayMs) : 0);
    }

    /**
     * Joins the conference, after it went live.
     */
    void joinConference()
    {
        this.conference.joinConferenceRoom();
    }

    /**
     * Closes the current connection and schedules a new attempt after a random delay, which grows with every
     * failed attempt.
     */
    private synchronized void reconnect()
    {
        if (stopped)
        {
            return;
        }

        closeConnection();
        cancelReconnect();

        long maxDelay = Math.min(MAX_RECONNECT_DELAY_MS, reconnectBaseDelayMs << Math.min(failedAttempts, 4));
        long delay = (long)(random.getAsDouble() * maxDelay);
        failedAttempts++;

        logger.info("Reconnecting visitors queue in " + delay + " ms.");

        reconnectTask = new TimerTask()
        {
            @Override
            public void run()
            {
                connect();
            }
        };
        connectTimer.schedule(reconnectTask, delay);
    }

    /**
     * One connection attempt to the service. A new attempt gets a new instance, so that late events of an earlier
     * attempt can be told apart and ignored. Jetty requires a listener class to be public.
     * Jetty delivers frames to a {@link Session.Listener} only after a demand, which
     * {@link Session.Listener.AutoDemanding} makes automatically.
     */
    public static class Connection
        implements Session.Listener.AutoDemanding
    {
        /**
         * The client this connection belongs to.
         */
        private final WebsocketClient client;

        /**
         * The session once open, otherwise null.
         */
        private volatile Session session;

        /**
         * Whether {@link #close()} was called.
         */
        private volatile boolean closed = false;

        private Connection(WebsocketClient client)
        {
            this.client = client;
        }

        @Override
        public void onWebSocketOpen(Session session)
        {
            if (closed)
            {
                session.close();
                return;
            }

            client.onConnectionOpen(this, session);
        }

        @Override
        public void onWebSocketText(String message)
        {
            if (!closed)
            {
                client.onText(message);
            }
        }

        @Override
        public void onWebSocketError(Throwable cause)
        {
            client.onConnectionFailed(this, "error: " + cause);
        }

        @Override
        public void onWebSocketClose(int statusCode, String reason)
        {
            client.onConnectionFailed(this, "closed: " + statusCode + " " + reason);
        }

        /**
         * Closes the session, if open. A session that opens later is closed when it opens.
         */
        void close()
        {
            closed = true;

            Session s = this.session;
            if (s != null)
            {
                s.close();
            }
        }
    }
}
