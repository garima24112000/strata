package io.github.garima24112000.strata.engine;

/**
 * A reply released by a connection's reply gate (ADR-003, section 1).
 *
 * @param result what the client receives
 * @param seq the command's seq, or 0 if it got none
 * @param position the command's position in the history: its seq for a write, otherwise the last
 *     assigned seq when it executed
 * @param time the command's executor time (ADR-009, section 1), for the history checker
 * @param closeConnection whether the connection closes after this reply ({@code QUIT}, a protocol error)
 * @param ticket the ticket the command was submitted with
 */
public record Reply(Result result, long seq, long position, long time, boolean closeConnection, Ticket ticket) {
}
