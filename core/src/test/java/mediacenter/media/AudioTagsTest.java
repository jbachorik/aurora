package mediacenter.media;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AudioTagsTest {

    private static byte[] frame(String id, int encoding, byte[] text, boolean synchsafe) {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.writeBytes(id.getBytes(StandardCharsets.ISO_8859_1));
        int size = text.length + 1;
        if (synchsafe) {
            frame.writeBytes(new byte[] {(byte) (size >> 21 & 0x7F), (byte) (size >> 14 & 0x7F), (byte) (size >> 7 & 0x7F),
                (byte) (size & 0x7F)});
        } else {
            frame.writeBytes(ByteBuffer.allocate(4).putInt(size).array());
        }
        frame.writeBytes(new byte[] {0, 0, (byte) encoding});
        frame.writeBytes(text);
        return frame.toByteArray();
    }

    private static byte[] id3(int version, byte[]... frames) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (byte[] frame : frames) {
            body.writeBytes(frame);
        }
        int size = body.size();
        ByteArrayOutputStream tag = new ByteArrayOutputStream();
        tag.writeBytes(new byte[] {'I', 'D', '3', (byte) version, 0, 0,
            (byte) (size >> 21 & 0x7F), (byte) (size >> 14 & 0x7F), (byte) (size >> 7 & 0x7F), (byte) (size & 0x7F)});
        tag.writeBytes(body.toByteArray());
        tag.writeBytes(new byte[64]);
        return tag.toByteArray();
    }

    @Test
    @DisplayName("an ID3v2.3 tag gives title, artist, album and a numbered genre's name")
    void id3v23() {
        AudioTags.Tags tags = AudioTags.id3(id3(3,
                frame("TIT2", 0, "Blackbird".getBytes(StandardCharsets.ISO_8859_1), false),
                frame("TPE1", 1, "﻿Alter Bridge".getBytes(StandardCharsets.UTF_16LE), false),
                frame("TALB", 0, "Blackbird".getBytes(StandardCharsets.ISO_8859_1), false),
                frame("TCON", 0, "(17)".getBytes(StandardCharsets.ISO_8859_1), false)));
        assertEquals(Optional.of("Blackbird"), tags.title());
        assertEquals(Optional.of("Alter Bridge"), tags.artist());
        assertEquals(Optional.of("Blackbird"), tags.album());
        assertEquals(Optional.of("Rock"), tags.genre());
    }

    @Test
    @DisplayName("an ID3v2.4 tag's sizes are synchsafe and its text may be UTF-8")
    void id3v24() {
        AudioTags.Tags tags = AudioTags.id3(id3(4,
                frame("TIT2", 3, "Žlutá ponorka".getBytes(StandardCharsets.UTF_8), true),
                frame("TCON", 3, "Folk".getBytes(StandardCharsets.UTF_8), true)));
        assertEquals(Optional.of("Žlutá ponorka"), tags.title());
        assertEquals(Optional.of("Folk"), tags.genre());
        assertEquals(Optional.empty(), tags.artist());
    }

    @Test
    @DisplayName("a FLAC file's Vorbis comments give the same, whatever their keys' case")
    void flac() {
        ByteArrayOutputStream comments = new ByteArrayOutputStream();
        ByteBuffer number = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        byte[] vendor = "ref".getBytes(StandardCharsets.UTF_8);
        comments.writeBytes(number.putInt(0, vendor.length).array().clone());
        comments.writeBytes(vendor);
        String[] entries = {"title=Hope", "ARTIST=Apocalyptica", "Album=Cult", "GENRE=Cello Metal"};
        comments.writeBytes(number.putInt(0, entries.length).array().clone());
        for (String entry : entries) {
            byte[] bytes = entry.getBytes(StandardCharsets.UTF_8);
            comments.writeBytes(number.putInt(0, bytes.length).array().clone());
            comments.writeBytes(bytes);
        }
        byte[] block = comments.toByteArray();
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        file.writeBytes("fLaC".getBytes(StandardCharsets.ISO_8859_1));
        file.writeBytes(new byte[] {0, 0, 0, 34});
        file.writeBytes(new byte[34]);
        file.writeBytes(new byte[] {(byte) 0x84, (byte) (block.length >> 16), (byte) (block.length >> 8), (byte) block.length});
        file.writeBytes(block);
        AudioTags.Tags tags = AudioTags.flac(file.toByteArray());
        assertEquals(Optional.of("Hope"), tags.title());
        assertEquals(Optional.of("Apocalyptica"), tags.artist());
        assertEquals(Optional.of("Cult"), tags.album());
        assertEquals(Optional.of("Cello Metal"), tags.genre());
    }

    @Test
    @DisplayName("no tag, or nonsense, gives nothing")
    void none() {
        assertEquals(AudioTags.Tags.NONE, AudioTags.id3(new byte[] {1, 2, 3}));
        assertEquals(AudioTags.Tags.NONE, AudioTags.flac("fLaC".getBytes(StandardCharsets.ISO_8859_1)));
    }
}
