package ssg.legoflow.network.ldap.server;

import ssg.legoflow.network.ldap.control.LdapControl;
import ssg.legoflow.network.ldap.protocol.*;
import java.util.ArrayList;
import java.util.List;

/**
 * Transport-agnostic request dispatch for the LDAP server (enforce_dpdf
 * Phase 5): maps a decoded {@link LdapMessage} to its response messages in
 * wire order.
 *
 * <p>Single-branch module (enforce_dpdf D-21 removed the socket
 * variant): the DP/DF/service branch ({@code LdapServerServiceHandler})
 * sends each response over the client's pipeline transport. The
 * protocol logic (operation → backend call → result mapping) lives here
 * and only here.
 *
 * <p>Operations that carry no response (unbind, abandon) return an empty
 * list — the socket branch's read loop terminates on the client's
 * connection close.
 *
 * @since 0.3.0
 */
public final class LdapRequestDispatcher {

    private final DirectoryBackend backend;

    public LdapRequestDispatcher(DirectoryBackend backend) {
        this.backend = backend;
    }

    /**
     * Handles one request.
     *
     * @param request the decoded request
     * @return the response messages, in the order they must be written
     *         (a search yields one message per entry plus the done, same
     *         as the socket branch always sent them)
     */
    public List<LdapMessage> handle(LdapMessage request) {
        int msgId = request.messageId();
        List<LdapMessage> responses = new ArrayList<>();
        switch (request.protocolOp()) {
            case BindRequest bind -> responses.add(message(msgId,
                    new BindResponse(backend.bind(bind), null), request.controls()));
            case UnbindRequest _ -> {
                // No response; connection will close
            }
            case SearchRequest search -> {
                for (SearchResultEntry entry : backend.search(search)) {
                    responses.add(message(msgId, entry, List.of()));
                }
                responses.add(message(msgId, SearchResultDone.success(), request.controls()));
            }
            case CompareRequest compare -> responses.add(message(msgId,
                    backend.compare(compare) ? CompareResponse.compareTrue() : CompareResponse.compareFalse(),
                    request.controls()));
            case AddRequest add -> responses.add(message(msgId,
                    new AddResponse(backend.add(add)), request.controls()));
            case DeleteRequest del -> responses.add(message(msgId,
                    new DeleteResponse(backend.delete(del)), request.controls()));
            case ModifyRequest mod -> responses.add(message(msgId,
                    new ModifyResponse(backend.modify(mod)), request.controls()));
            case ModifyDnRequest modDn -> responses.add(message(msgId,
                    new ModifyDnResponse(backend.modifyDn(modDn)), request.controls()));
            case ExtendedRequest ext -> responses.add(message(msgId,
                    backend.extended(ext), request.controls()));
            case AbandonRequest _ -> {
                // No response for abandon
            }
            default -> {
                LdapResult error = LdapResult.of(LdapResultCode.UNWILLING_TO_PERFORM,
                        "Unsupported operation");
                responses.add(message(msgId, new ExtendedResponse(error, null, null),
                        request.controls()));
            }
        }
        return responses;
    }

    private static LdapMessage message(int msgId, LdapProtocolOp op, List<LdapControl> controls) {
        return new LdapMessage(msgId, op, controls);
    }
}
