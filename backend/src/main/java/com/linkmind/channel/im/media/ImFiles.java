package com.linkmind.channel.im.media;

import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpRange;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

@RestController
@RequestMapping("/api/im/media")
record ImFiles(AccountAccess access, ImMedia media, AttachmentMapper mapper) {
    @PostMapping
    ImMedia.Descriptor upload(HttpServletRequest request, @RequestParam UUID roomId, @RequestParam long epoch,
                              @RequestParam MultipartFile file) throws IOException {
        return media.upload(access.requireWorkspace(request), roomId, epoch, file);
    }

    @GetMapping({"/{id}", "/{id}/{variant:thumbnail}"})
    void get(HttpServletRequest request, HttpServletResponse response, @PathVariable UUID id,
             @PathVariable(required = false) String variant,
             @RequestParam(defaultValue = "false") boolean download) throws IOException {
        UUID owner = ImMedia.uuid(access.requireWorkspace(request));
        var file = ImMedia.require(mapper.visible(owner, id));
        boolean thumbnail = variant != null;
        if (thumbnail && !file.thumbnail()) throw ImMedia.missing();
        String mime = thumbnail ? "image/jpeg" : file.mime();
        boolean save = download || mime.equals("application/octet-stream");
        var disposition = save ? ContentDisposition.attachment() : ContentDisposition.inline();
        String tag = "\"" + id + (thumbnail ? "-thumb" : "") + (save ? "-download" : "") + "\"";
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Cross-Origin-Resource-Policy", "same-origin");
        response.setHeader("Content-Security-Policy", "default-src 'none'; sandbox");
        response.setHeader("Content-Disposition", disposition.filename(file.name(), StandardCharsets.UTF_8).build().toString());
        response.setHeader("Cache-Control", "private, no-cache, must-revalidate");
        response.setHeader("ETag", tag);
        response.setHeader("Accept-Ranges", "bytes");
        if (tag.equals(request.getHeader("If-None-Match"))) {
            response.setStatus(304);
            return;
        }

        byte[] preview = thumbnail ? mapper.thumbnail(id).data() : null;
        long size = thumbnail ? preview.length : file.bytes();
        long from = 0, to = size - 1;
        String range = request.getHeader("Range"), validator = request.getHeader("If-Range");
        if (range != null && (validator == null || validator.equals(tag))) {
            try {
                var ranges = HttpRange.parseRanges(range);
                if (ranges.size() != 1) throw new IllegalArgumentException();
                from = ranges.getFirst().getRangeStart(size);
                to = ranges.getFirst().getRangeEnd(size);
                if (from < 0 || from > to || to >= size) throw new IllegalArgumentException();
            } catch (IllegalArgumentException invalid) {
                response.setHeader("Content-Range", "bytes */" + size);
                response.setStatus(416);
                return;
            }
            response.setStatus(206);
            response.setHeader("Content-Range", "bytes " + from + "-" + to + "/" + size);
        }
        response.setContentType(mime);
        response.setContentLengthLong(to - from + 1);
        if ("HEAD".equals(request.getMethod())) return;
        var out = response.getOutputStream();
        if (preview != null) {
            out.write(preview, (int) from, (int) (to - from + 1));
            return;
        }
        while (from <= to) {
            // Release the DB connection before a potentially slow network write.
            var part = mapper.part(id, (int) (from / ImMedia.PART)).data();
            int start = (int) (from % ImMedia.PART);
            int count = (int) Math.min(part.length - start, to - from + 1);
            if (count <= 0) throw new IOException("Incomplete attachment");
            out.write(part, start, count);
            from += count;
        }
    }
}
