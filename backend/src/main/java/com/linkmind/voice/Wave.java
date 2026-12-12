package com.linkmind.voice;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;

/** PCM16 mono. Keep the browser and the two channel conversions on one lossless format. */
public record Wave(int rate, byte[] pcm) {
    public static final int MAX_BYTES = 10_000_000;

    public static Wave read(byte[] bytes) {
        var data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        require(bytes.length >= 44 && data.getInt() == 0x46464952 && data.getInt() == bytes.length - 8
                && data.getInt() == 0x45564157);
        int rate = 0;
        while (data.remaining() >= 8) {
            int tag = data.getInt(), size = data.getInt(), start = data.position();
            require(size >= 0 && size <= data.remaining());
            if (tag == 0x20746d66) {
                require(size >= 16 && data.getShort() == 1 && data.getShort() == 1);
                rate = data.getInt();
                require(rate >= 8000 && rate <= 48000 && data.getInt() == 2 * rate
                        && data.getShort() == 2 && data.getShort() == 16);
            } else if (tag == 0x61746164) {
                require(rate > 0 && size > 0 && size % 2 == 0);
                return new Wave(rate, Arrays.copyOfRange(bytes, start, start + size));
            }
            require(size + (size & 1) <= bytes.length - start);
            data.position(start + size + (size & 1));
        }
        throw new IllegalArgumentException("缺少音频数据");
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("需要 16 位单声道 WAV 音频");
    }

    public double seconds() { return pcm.length / (2.0 * rate); }

    public byte[] bytes() {
        return ByteBuffer.allocate(pcm.length + 44).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x46464952).putInt(pcm.length + 36).putInt(0x45564157)
                .putInt(0x20746d66).putInt(16).putShort((short)1).putShort((short)1)
                .putInt(rate).putInt(rate * 2).putShort((short)2).putShort((short)16)
                .putInt(0x61746164).putInt(pcm.length).put(pcm).array();
    }

    static Wave join(List<Wave> clips) {
        int rate = clips.getFirst().rate();
        var pcm = new ByteArrayOutputStream();
        for (var clip : clips) {
            require(rate == clip.rate && pcm.size() + clip.pcm.length <= 48_000_000);
            pcm.writeBytes(clip.pcm);
        }
        return new Wave(rate, pcm.toByteArray());
    }
}
