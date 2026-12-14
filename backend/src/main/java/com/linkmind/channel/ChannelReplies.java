package com.linkmind.channel;

import com.linkmind.channel.ChannelMapper.Replies;
import com.linkmind.conversation.RuntimeSettings;
import com.linkmind.model.ModelCatalog;
import com.linkmind.model.ModelCatalog.Choice;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public record ChannelReplies(ChannelMapper mapper, ModelCatalog models, RuntimeSettings runtime) {
    public record Route(Choice choice, String effort, boolean search, boolean participantSearch) {}

    public Route current(String owner, java.util.UUID connection) {
        return resolve(owner, mapper.replies(owner,connection).orElseThrow(ChannelInbox::missing));
    }

    public void validate(String owner, String app, Choice choice) {
        var saved = mapper.application(owner,app).flatMap(c -> mapper.replies(owner,c.id()))
                .filter(r -> r.provider().equals(choice.provider()) && r.model().equals(choice.model()));
        validate(owner, saved.orElseGet(() -> new Replies(null, 0, choice.provider(), choice.model(), null, true, false)));
    }

    private void validate(String owner, Replies settings) {
        snapshot(owner, resolve(owner, settings));
    }

    public java.util.Map<String,Object> observation(String owner, java.util.UUID connection) {
        var route=current(owner,connection);
        var input=new java.util.HashMap<String,Object>();
        input.put("provider",route.choice().provider());
        input.put("model",route.choice().model());
        input.put("configuration",snapshot(owner,route));
        return input;
    }

    ModelCatalog.Settings snapshot(String owner, Route route) {
        return runtime.snapshot(owner, route.choice(), models.settings(route.choice(), route.effort()));
    }

    void save(String owner, Replies settings) {
        var prior = mapper.replies(owner,settings.connection()).orElseThrow(ChannelInbox::missing);
        // Revoking search must remain possible even if the saved model is temporarily unavailable.
        if (!prior.provider().equals(settings.provider()) || !prior.model().equals(settings.model())
                || !java.util.Objects.equals(prior.effort(), settings.effort())) validate(owner, settings);
        if (mapper.saveReplies(owner, settings) != 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "回复设置已变化，请核对最新设置");
    }

    private Route resolve(String owner, Replies settings) {
        boolean follow = "".equals(settings.provider()) && "".equals(settings.model());
        var catalog = models.availableModels();
        var selected = (follow ? runtime.models(owner, catalog) : catalog).stream().filter(ModelCatalog.AvailableModel::toolCalling)
                .filter(m -> follow || (m.provider().equals(settings.provider()) && m.model().equals(settings.model())))
                .findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择可用且支持工具调用的模型"));
        String effort = settings.effort() == null ? selected.preferredEffort() : settings.effort();
        if (effort == null) effort = selected.defaultEffort();
        if (effort != null && !selected.reasoningEfforts().contains(effort))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "所选模型不支持这个思考强度");
        return new Route(new Choice(selected.provider(), selected.model()), effort, settings.search(), settings.participantSearch());
    }
}
