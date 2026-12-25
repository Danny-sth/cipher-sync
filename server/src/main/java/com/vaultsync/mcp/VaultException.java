package com.vaultsync.mcp;

/** A refusal whose message is written for the agent that made the call. */
public class VaultException extends RuntimeException {
    public VaultException(String message) {
        super(message);
    }
}
