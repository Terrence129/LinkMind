package com.linkmind.channel.wechat;

import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

@RestController
record WechatUploads(AccountAccess access, ChannelMapper mapper, WechatArchive identity, WechatClient client) {

    record Uploaded(UUID id,String filename,long bytes,String sha256) {}

    @PostMapping("/api/wechat/uploads")
    Uploaded upload(HttpServletRequest request,@RequestParam MultipartFile file,@RequestParam UUID connection) {
        String owner=access.requireOwner(request);
        String name=file.getOriginalFilename();
        if (file.isEmpty() || name==null || name.isBlank() || name.length()>240 || name.equals(".") || name.equals("..")
                || name.chars().anyMatch(ch -> Character.isISOControl(ch) || ch=='/' || ch=='\\' || ch=='"'))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"文件为空或名称无效");
        var route=mapper.connection(owner,connection).filter(c -> c.enabled() && c.application().equals(identity.application())).orElseThrow(ChannelInbox::inactive);
        var grant=mapper.permissions(owner,connection).filter(p -> p.connection().equals(connection) && p.version()==route.version()
                && p.canInitiate()).orElseThrow(ChannelInbox::inactive);
        try {
            identity.verify(route);
            String type=file.getContentType();
            if (type==null || type.chars().anyMatch(Character::isISOControl)) type="application/octet-stream";
            var source=client.upload(route.accountId(),name,type,file);
            identity.verify(route);
            var item=new ChannelMapper.Attachment(UUID.randomUUID(),connection,source.get("id").asString(),
                    name,file.getSize(),source.get("sha256").asString());
            if (mapper.rememberUpload(item,grant.version())!=1) throw ChannelInbox.inactive();
            return new Uploaded(item.id(),name,item.bytes(),item.sha256());
        } catch (WechatClient.Unavailable | IllegalArgumentException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"无法核对上传文件，请检查当前账号和连接");
        }
    }
}
