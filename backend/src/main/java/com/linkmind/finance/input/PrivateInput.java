package com.linkmind.finance.input;

import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * POST /api/conversations/{id}/private-inputs accepts Upload as application/json, never multipart.
 * Inspect or revoke with GET / DELETE /{privateInputRef}. POST /{privateInputRef}/confirm takes Confirm.
 * Only this record, without the request, filename or user-supplied text, is returned to the browser.
 * SessionService.submit calls PrivateInputs.bind(owner, conversationId, messageId, List&lt;UUID&gt; refs)
 * after stamping conversation_web_input, even for empty references. Ordinary conversations with no
 * temporary materials do no private input I/O. This associates continuations with the original login.
 * The confirmed pair (privateInputRef,inputRev) denotes immutable content. A replacement gets a new id.
 */
public record PrivateInput(UUID privateInputRef, int inputRev, Kind kind, State state, Instant expiresAt,
                           List<String> checks) {
    public enum Kind { portfolio, quote, fx, action, filing }
    public enum State { pending, confirmed, revoked }
    public enum Retention { memory, saved }
    public enum Purpose { display, calculate, export, observe }

    /** GET on the collection lists only this conversation's active personal observation sources.
     * groupRef is an opaque grouping key, never a security id. Reuse a selected privateInputRef for seriesRef. */
    public record Series(UUID privateInputRef, int inputRev, Kind kind, State state,
                         Instant confirmedAt, Instant expiresAt, UUID groupRef) {}

    /**
     * Request purposes include display and calculate. Export is separately optional.
     * Times use ISO 8601 with an offset, monetary values, ratios and quantities are plain decimal strings.
     * portfolio data: {asOf,baseCurrency,positions,quotes?,fx?,actions?,ledger?,funds?}. The server assigns portfolioVersion.
     * Position: {positionId:UUID,kind:security,market:MIC,instrument:listing UUID,currency,quantity,
     *            corporateActionBasis,cost?} or {positionId:UUID,kind:cash|liability,currency,cash}.
     * Optional ledger entry: {at,kind:opening|deposit|withdrawal|dividend|fee|trade|closing,amount,currency,fx?,before?}.
     * A fund breakdown is {instrument,asOf,parts:[{instrument,weight}]} with weights in decimal fractions.
     * quote, fx or action data: {asOf,quotes|fx|actions} with exactly the corresponding array.
     * Quote: {instrument,currency,price,multiplier,corporateActionBasis,tick}.
     * Fx: {from,to,rate,tick}. One unit of from buys rate units of to.
     * Action: {instrument,effectiveAt,splitRatio,cashPerShare,currency,tick}.
     * Tick: {source,observedAt,receivedAt,zone,session,delayStatus}. Local snapshots cannot assert realtime.
     * filing data: {format:pdf|ixbrl|json,contentBase64,seriesRef?}. No path, URL, filename or private preview.
     * Only a saved, personally authored JSON table may opt into purposes += "observe". An explicit seriesRef
     * links it to a previous approved table. Omit for a new group. Work separately confirms any subscription.
     * DELETE /{privateInputRef} withdraws the entire source and removes its table.
     */
    public record Upload(UUID operationId, Kind kind, Retention retention, List<Purpose> purposes, JsonNode data) {
        @Override public String toString() { return "Upload[redacted]"; }
    }

    public record Confirm(UUID operationId, int expectedRev) {}
}
