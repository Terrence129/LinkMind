package com.linkmind.conversation.assistant;

/** Presentation hints only. Every command still validates its own authorization. */
public record EntryCapabilities(boolean send, boolean fork, boolean organize, boolean delegate,
                                boolean work, boolean notices, boolean running, String reason) {}
