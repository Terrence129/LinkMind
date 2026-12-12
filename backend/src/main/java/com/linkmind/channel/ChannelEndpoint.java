package com.linkmind.channel;

import com.linkmind.model.ModelCatalog.Choice;
/** Connection controls for the selected local transport. History and sending are separate grants. */
public interface ChannelEndpoint {
    String application();
    boolean configuredFor(String owner);
    String status(String owner);
    String refresh(String owner);
    void enable(String owner, Choice choice);
    void disable(String owner);
}
