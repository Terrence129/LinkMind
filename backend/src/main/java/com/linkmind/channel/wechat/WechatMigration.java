package com.linkmind.channel.wechat;

import com.linkmind.channel.ChannelMapper.Connection;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Only accept local, offline copies prepared for this exact binding. No filesystem paths come from HTTP. */
final class WechatMigration {
    static WechatStore.Install prepared(Path root,Connection old) throws IOException {
        Path directory=root.resolve(old.id().toString());
        var properties=new Properties();
        if (!directory.toRealPath().getParent().equals(root.toRealPath()) || Files.isSymbolicLink(directory))
            throw new IOException();
        try (var file=Files.newInputStream(directory.resolve("migration.properties"),LinkOption.NOFOLLOW_LINKS)) {
            properties.load(file);
        }
        String server=properties.getProperty("server");
        if (server==null || server.isBlank() || !old.ownerId().equals(properties.getProperty("owner"))
                || !old.accountId().equals(properties.getProperty("account"))
                || !old.ownUsername().equals(properties.getProperty("username"))
                || !Long.toString(old.version()).equals(properties.getProperty("version"))
                || !Long.toString(old.cursor()).equals(properties.getProperty("cursor"))) throw new IOException();
        return new WechatStore.Install(old.ownerId(),old.id(),old.accountId(),server,"OFF",null,UUID.randomUUID());
    }
}
