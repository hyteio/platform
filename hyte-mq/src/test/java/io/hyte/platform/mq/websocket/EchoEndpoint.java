package io.hyte.platform.mq.websocket;

import jakarta.websocket.OnMessage;
import jakarta.websocket.server.ServerEndpoint;

/**
 * A Jakarta WebSocket endpoint served through pax-web, as a hosted web application's WebSockets
 * are: the distribution ITs package it into a bundle that registers it as a pax-web Whiteboard
 * WebSocket service ({@code DistroTestSupport.deployWebSocketEchoBundle}), so a WebSocket travels the
 * whole Jetty configuration of etc/org.ops4j.pax.web.cfg. Echoes every text message.
 */
@ServerEndpoint(EchoEndpoint.PATH)
public class EchoEndpoint {

    public static final String PATH = "/hyte-it/echo";

    @OnMessage
    public String echo(String message) {
        return message;
    }
}
