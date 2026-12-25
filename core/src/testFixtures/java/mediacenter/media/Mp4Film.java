package mediacenter.media;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * A film with real sample tables: two pictures a second, a keyframe every five
 * seconds, a sound a second, in chunks of a second each. Each sample is four
 * bytes, its own number, the sounds' counted from {@link #SOUNDS}.
 */
public final class Mp4Film {

    public static final int SOUNDS = 1_000_000;

    private Mp4Film() {
    }

    private interface Content {
        void write(DataOutputStream out) throws IOException;
    }

    public static byte[] ofSeconds(int seconds) {
        try {
            byte[] type = box("ftyp", out -> out.writeBytes("isom\0\0\0\0isom"));
            int index = index(seconds, 0).length;
            ByteArrayOutputStream film = new ByteArrayOutputStream();
            film.write(type);
            film.write(index(seconds, type.length + index + 8));
            film.write(box("mdat", out -> {
                for (int second = 0; second < seconds; second++) {
                    out.writeInt(2 * second);
                    out.writeInt(2 * second + 1);
                    out.writeInt(SOUNDS + second);
                }
            }));
            return film.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] index(int seconds, int media) throws IOException {
        return box("moov", out -> {
            out.write(box("mvhd", mvhd -> {
                ints(mvhd, 0, 0, 0, 1000, seconds * 1000);
                mvhd.write(new byte[80]);
            }));
            out.write(track("vide", seconds, 2, media));
            out.write(track("soun", seconds, 1, media + 8));
        });
    }

    private static byte[] track(String kind, int seconds, int perSecond, int media) throws IOException {
        boolean pictures = kind.equals("vide");
        return box("trak", trak -> {
            trak.write(box("tkhd", tkhd -> {
                ints(tkhd, 7, 0, 0, 1, 0, seconds * 1000);
                tkhd.write(new byte[60]);
            }));
            trak.write(box("mdia", mdia -> {
                mdia.write(box("mdhd", mdhd -> ints(mdhd, 0, 0, 0, perSecond, seconds * perSecond, 0)));
                mdia.write(box("hdlr", hdlr -> {
                    ints(hdlr, 0, 0);
                    hdlr.writeBytes(kind);
                    hdlr.write(new byte[13]);
                }));
                mdia.write(box("minf", minf -> minf.write(box("stbl", stbl -> {
                    stbl.write(box("stsd", stsd -> {
                        ints(stsd, 0, 1);
                        stsd.write(box(pictures ? "avc1" : "mp4a", entry -> entry.write(new byte[28])));
                    }));
                    stbl.write(box("stts", stts -> ints(stts, 0, 1, seconds * perSecond, 1)));
                    if (pictures) {
                        stbl.write(box("stss", stss -> {
                            ints(stss, 0, (seconds + 4) / 5);
                            for (int second = 0; second < seconds; second += 5) {
                                stss.writeInt(2 * second + 1);
                            }
                        }));
                    }
                    stbl.write(box("stsc", stsc -> ints(stsc, 0, 1, 1, perSecond, 1)));
                    stbl.write(box("stsz", stsz -> {
                        ints(stsz, 0, 0, seconds * perSecond);
                        for (int i = 0; i < seconds * perSecond; i++) {
                            stsz.writeInt(4);
                        }
                    }));
                    stbl.write(box("stco", stco -> {
                        ints(stco, 0, seconds);
                        for (int second = 0; second < seconds; second++) {
                            stco.writeInt(media + 12 * second);
                        }
                    }));
                }))));
            }));
        });
    }

    private static void ints(DataOutputStream out, int... values) throws IOException {
        for (int value : values) {
            out.writeInt(value);
        }
    }

    private static byte[] box(String name, Content content) throws IOException {
        ByteArrayOutputStream inside = new ByteArrayOutputStream();
        content.write(new DataOutputStream(inside));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(inside.size() + 8);
        out.writeBytes(name);
        inside.writeTo(out);
        return bytes.toByteArray();
    }
}
