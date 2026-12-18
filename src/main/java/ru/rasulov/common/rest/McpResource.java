package ru.rasulov.common.rest;

import ru.rasulov.common.impl.tools.McpServer;

import javax.inject.Inject;
import javax.inject.Named;
import javax.ws.rs.Consumes;
import javax.ws.rs.HeaderParam;
import javax.ws.rs.POST;
import javax.ws.rs.Path;
import javax.ws.rs.Produces;
import javax.ws.rs.core.HttpHeaders;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import java.util.UUID;

/**
 * {@code POST /mcp}: the MCP endpoint (Streamable HTTP transport, JSON answers). A message that needs no answer (a
 * notification) gets {@code 202} without a body. There is no stream: {@code GET} and {@code DELETE} are not offered, so
 * JAX-RS answers them with {@code 405}, which is what the transport allows a server without streams to do. The body is
 * taken as text and parsed by {@link McpServer}, so that a bad body is a JSON-RPC error and not a Jersey one.
 * <p>
 * Sessions: the server stores none. A request without {@code Mcp-Session-Id} gets a fresh one in the header of the
 * answer ({@code 200} and {@code 202}), which the client sends back from then on; a request that has one is passed on
 * as it is and the answer carries no header. The id is never checked: it only lets {@link McpServer} correlate the
 * trace lines of one client.
 * <p>
 * CSRF / DNS rebinding: {@link BearerGate} runs before any processing.
 */
@Named
@Path("/mcp")
@Consumes(MediaType.WILDCARD)
@Produces(MediaType.APPLICATION_JSON)
public class McpResource {

    static final String SESSION_HEADER = "Mcp-Session-Id";

    private final McpServer mcpServer;
    private final BearerGate gate;

    @Inject
    public McpResource(McpServer mcpServer, BearerGate gate) {
        this.mcpServer = mcpServer;
        this.gate = gate;
    }

    @POST
    public Response post(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
                         @HeaderParam("Origin") String origin,
                         @HeaderParam(SESSION_HEADER) String sessionId, String body) {
        gate.require(authorization, origin);
        boolean issued = sessionId == null || sessionId.isEmpty();
        String session = issued ? UUID.randomUUID().toString() : sessionId;
        String answer = mcpServer.handle(body, session);
        Response.ResponseBuilder response = answer == null ? Response.status(Response.Status.ACCEPTED) : Response.ok(answer);
        if (issued) {
            response.header(SESSION_HEADER, session);
        }
        return response.build();
    }
}
