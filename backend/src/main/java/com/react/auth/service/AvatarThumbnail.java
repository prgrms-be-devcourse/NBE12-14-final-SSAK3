package com.react.auth.service;

import com.drew.imaging.ImageProcessingException;
import com.drew.imaging.jpeg.JpegMetadataReader;
import com.drew.imaging.png.PngChunkReader;
import com.drew.imaging.png.PngChunkType;
import com.drew.lang.ByteArrayReader;
import com.drew.lang.SequentialByteArrayReader;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifIFD0Directory;
import com.drew.metadata.exif.ExifReader;
import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import org.springframework.http.MediaType;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.Color;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Set;

public final class AvatarThumbnail {
    static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int SIZE = 256;
    private static final long MAX_PIXELS = 32_000_000;

    private AvatarThumbnail() {}

    public static byte[] from(InputStream body, MediaType contentType) throws IOException {
        byte[] file = body.readNBytes(MAX_BYTES + 1);
        if (file.length > MAX_BYTES) throw invalid();
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(file))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw invalid();
            ImageReader reader = readers.next();
            try {
                boolean jpeg = reader.getFormatName().equalsIgnoreCase("JPEG");
                boolean png = reader.getFormatName().equalsIgnoreCase("PNG");
                if (!(jpeg && MediaType.IMAGE_JPEG.isCompatibleWith(contentType))
                        && !(png && MediaType.IMAGE_PNG.isCompatibleWith(contentType))) throw invalid();
                reader.setInput(stream, true, true);
                reader.addIIOReadWarningListener((source, warning) -> { throw invalid(); });
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || Math.max(width, height) > 16384
                        || (long) width * height > MAX_PIXELS) throw invalid();
                int side = Math.min(width, height);
                var params = reader.getDefaultReadParam();
                params.setSourceRegion(new Rectangle((width - side) / 2, (height - side) / 2, side, side));
                int sampling = Math.max(1, side / (SIZE * 2));
                params.setSourceSubsampling(sampling, sampling, 0, 0);
                return render(reader.read(0, params), orientation(file, jpeg));
            } finally {
                reader.dispose();
            }
        } catch (IOException | ImageProcessingException | IllegalArgumentException e) {
            throw invalid();
        }
    }

    private static int orientation(byte[] file, boolean jpeg) throws IOException, ImageProcessingException {
        // Read only EXIF, and never carry the original metadata into the thumbnail.
        Metadata metadata;
        var exif = new ExifReader();
        if (jpeg) {
            metadata = JpegMetadataReader.readMetadata(new ByteArrayInputStream(file), List.of(exif));
        } else {
            metadata = new Metadata();
            var chunks = new PngChunkReader().extract(new SequentialByteArrayReader(file), Set.of(PngChunkType.eXIf));
            for (var chunk : chunks) exif.extract(new ByteArrayReader(chunk.getBytes()), metadata);
        }
        var directory = metadata.getFirstDirectoryOfType(ExifIFD0Directory.class);
        Integer value = directory == null ? null : directory.getInteger(ExifIFD0Directory.TAG_ORIENTATION);
        return value == null ? 1 : value;
    }

    private static byte[] render(BufferedImage cropped, int orientation) throws IOException {
        var result = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB);
        var graphics = result.createGraphics();
        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, SIZE, SIZE);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.transform(switch (orientation) {
                case 2 -> new AffineTransform(-1, 0, 0, 1, SIZE, 0);
                case 3 -> new AffineTransform(-1, 0, 0, -1, SIZE, SIZE);
                case 4 -> new AffineTransform(1, 0, 0, -1, 0, SIZE);
                case 5 -> new AffineTransform(0, 1, 1, 0, 0, 0);
                case 6 -> new AffineTransform(0, 1, -1, 0, SIZE, 0);
                case 7 -> new AffineTransform(0, -1, -1, 0, SIZE, SIZE);
                case 8 -> new AffineTransform(0, -1, 1, 0, 0, SIZE);
                default -> new AffineTransform();
            });
            graphics.drawImage(cropped, 0, 0, SIZE, SIZE, null);
        } finally {
            graphics.dispose();
        }
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(result, "jpeg", bytes);
        return bytes.toByteArray();
    }

    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.INVALID_INPUT);
    }
}
