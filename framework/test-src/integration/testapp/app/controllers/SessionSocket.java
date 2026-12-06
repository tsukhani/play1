package controllers;

import java.util.TreeSet;

import play.mvc.WebSocketController;

/**
 * PF-263 fixture: answers a WebSocket with the session's {@code user} and the names of the
 * request's cookies, then closes it. Over HTTP/2 and HTTP/3 a client may send each cookie as a
 * field of its own, which the Extended CONNECT bootstrap has to join before the session is
 * restored from them.
 */
public class SessionSocket extends WebSocketController {

    public static void whoami() {
        outbound.send("user=" + session.get("user") + " cookies=" + new TreeSet<>(request.cookies.keySet()));
        disconnect();
    }
}
