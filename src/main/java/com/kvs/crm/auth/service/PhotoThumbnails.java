package com.kvs.crm.auth.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Copied from School ERP studentservice (com.kvs.student.service.PhotoThumbnails); keep the two in step.
 *
 * Small JPEG copies of stored photos for list avatars (?size=96 on the photo endpoint), so a list does not download
 * every original. A thumbnail is made on first request and kept in memory; a new upload is stored under a new path, so
 * a kept thumbnail can never show a replaced photo.
 */
@Component
@Slf4j
public class PhotoThumbnails {

    static final int MIN_SIZE = 32;
    static final int MAX_SIZE = 512;
    private static final int STEP = 32;
    private static final int KEPT = 500;

    private final Map<String, byte[]> kept = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
            return size() > KEPT;
        }
    });

    /** The sizes served: 32 to 512 pixels in steps of 32, so a caller cannot fill the memory with one copy per pixel size. */
    public static int normalise(int size) {
        int clamped = Math.max(MIN_SIZE, Math.min(MAX_SIZE, size));
        return (clamped + STEP - 1) / STEP * STEP;
    }

    /**
     * A JPEG whose shorter side is about `size` pixels (never larger than the original), or null when there is no
     * original or it cannot be read as an image. `storedPath` identifies the stored file; `original` reads it.
     */
    public byte[] thumbnail(String storedPath, int size, Supplier<byte[]> original) {
        int side = normalise(size);
        String key = storedPath + "@" + side;
        byte[] ready = kept.get(key);
        if (ready != null) {
            return ready;
        }
        byte[] bytes = original.get();
        if (bytes == null) {
            return null;
        }
        try {
            byte[] made = resize(bytes, side);
            if (made != null) {
                kept.put(key, made);
            }
            return made;
        } catch (Exception | OutOfMemoryError e) {
            log.warn("Could not make a {} px thumbnail of {}: {}", side, storedPath, e.toString());
            return null;
        }
    }

    static byte[] resize(byte[] bytes, int side) throws IOException {
        BufferedImage source;
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                return null;
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                // Decode a large photo at a fraction of its size: at least twice the target, so the final scaling stays sharp
                int shorter = Math.min(reader.getWidth(0), reader.getHeight(0));
                int skip = Math.max(1, shorter / (side * 2));
                ImageReadParam param = reader.getDefaultReadParam();
                param.setSourceSubsampling(skip, skip, 0, 0);
                source = reader.read(0, param);
            } finally {
                reader.dispose();
            }
        }
        int orientation = exifOrientation(bytes);
        boolean turned = orientation >= 5 && orientation <= 8;
        int w = source.getWidth();
        int h = source.getHeight();
        double scale = Math.min(1.0, (double) side / Math.min(w, h));
        int scaledW = Math.max(1, (int) Math.round(w * scale));
        int scaledH = Math.max(1, (int) Math.round(h * scale));
        int outW = turned ? scaledH : scaledW;
        int outH = turned ? scaledW : scaledH;

        BufferedImage out = new BufferedImage(outW, outH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setColor(Color.WHITE); // behind a transparent PNG
            g.fillRect(0, 0, outW, outH);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            AffineTransform t = orient(orientation, outW, outH);
            t.scale((double) scaledW / w, (double) scaledH / h);
            g.drawImage(source, t, null);
        } finally {
            g.dispose();
        }

        ByteArrayOutputStream bos = new ByteArrayOutputStream(8 * 1024);
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try (MemoryCacheImageOutputStream ios = new MemoryCacheImageOutputStream(bos)) {
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(0.82f);
            writer.setOutput(ios);
            writer.write(null, new IIOImage(out, null, null), param);
        } finally {
            writer.dispose();
        }
        return bos.toByteArray();
    }

    /** Maps the (already scaled) image onto the output so it is shown upright, as browsers show the original. */
    private static AffineTransform orient(int orientation, int outW, int outH) {
        return switch (orientation) {
            case 2 -> new AffineTransform(-1, 0, 0, 1, outW, 0);
            case 3 -> new AffineTransform(-1, 0, 0, -1, outW, outH);
            case 4 -> new AffineTransform(1, 0, 0, -1, 0, outH);
            case 5 -> new AffineTransform(0, 1, 1, 0, 0, 0);
            case 6 -> new AffineTransform(0, 1, -1, 0, outW, 0);
            case 7 -> new AffineTransform(0, -1, -1, 0, outW, outH);
            case 8 -> new AffineTransform(0, -1, 1, 0, 0, outH);
            default -> new AffineTransform();
        };
    }

    /** The EXIF orientation (1 to 8) of a JPEG, as set by phone cameras; 1 when there is none. ImageIO ignores it. */
    static int exifOrientation(byte[] b) {
        if (b.length < 4 || (b[0] & 0xFF) != 0xFF || (b[1] & 0xFF) != 0xD8) {
            return 1;
        }
        int p = 2;
        while (p + 4 <= b.length && (b[p] & 0xFF) == 0xFF) {
            int marker = b[p + 1] & 0xFF;
            if (marker == 0xDA || marker == 0xD9) {
                break;
            }
            int length = ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
            int start = p + 4;
            if (marker == 0xE1 && start + 14 <= b.length && b[start] == 0x45 && b[start + 1] == 0x78 && b[start + 2] == 0x69 && b[start + 3] == 0x66) {
                int tiff = start + 6;
                boolean little = b[tiff] == 0x49; // "II": little-endian
                int ifd = tiff + (int) u(b, tiff + 4, 4, little);
                if (ifd < tiff || ifd + 2 > b.length) {
                    return 1;
                }
                int entries = (int) u(b, ifd, 2, little);
                for (int i = 0; i < entries; i++) {
                    int entry = ifd + 2 + i * 12;
                    if (entry + 12 > b.length) {
                        return 1;
                    }
                    if (u(b, entry, 2, little) == 0x0112) {
                        long value = u(b, entry + 8, 2, little);
                        return value >= 1 && value <= 8 ? (int) value : 1;
                    }
                }
                return 1;
            }
            if (length < 2) {
                return 1;
            }
            p = start + length - 2;
        }
        return 1;
    }

    private static long u(byte[] b, int at, int n, boolean little) {
        long v = 0;
        for (int i = 0; i < n; i++) {
            int x = at + i < b.length ? b[at + i] & 0xFF : 0;
            v = little ? v | ((long) x << (8 * i)) : (v << 8) | x;
        }
        return v;
    }
}
