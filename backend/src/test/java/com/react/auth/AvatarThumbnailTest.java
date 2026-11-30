package com.react.auth;

import com.react.auth.service.AvatarThumbnail;
import com.react.global.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AvatarThumbnailTest {
    @Test
    void 휴대폰_사진의_회전을_반영하고_원본_메타데이터를_제거한다() throws IOException {
        var original = new BufferedImage(300, 200, BufferedImage.TYPE_INT_RGB);
        var graphics = original.createGraphics();
        graphics.setColor(Color.RED);
        graphics.fillRect(0, 0, 150, 200);
        graphics.setColor(Color.BLUE);
        graphics.fillRect(150, 0, 150, 200);
        graphics.dispose();
        var jpeg = new ByteArrayOutputStream();
        ImageIO.write(original, "jpeg", jpeg);
        byte[] rotated = withClockwiseOrientation(jpeg.toByteArray());
        byte[] thumbnail = AvatarThumbnail.from(new ByteArrayInputStream(rotated), MediaType.IMAGE_JPEG);
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(thumbnail));
        assertThat(new Color(decoded.getRGB(128, 40)).getRed()).isGreaterThan(240);
        assertThat(new Color(decoded.getRGB(128, 220)).getBlue()).isGreaterThan(240);
        assertThat(HexFormat.of().formatHex(thumbnail)).doesNotContain("457869660000");
    }

    @Test
    void 최대_크기를_넘는_이미지는_저장하지_않는다() {
        byte[] file = new byte[2 * 1024 * 1024 + 1];
        assertThatThrownBy(() -> AvatarThumbnail.from(new ByteArrayInputStream(file), MediaType.IMAGE_PNG))
                .isInstanceOf(BusinessException.class);
    }

    private byte[] withClockwiseOrientation(byte[] jpeg) throws IOException {
        // EXIF TIFF IFD0 with a single Orientation tag (6 = rotate clockwise).
        byte[] exif = HexFormat.of().parseHex("4578696600004d4d002a00000008000101120003000000010006000000000000");
        var bytes = new ByteArrayOutputStream();
        var output = new DataOutputStream(bytes);
        output.write(jpeg, 0, 2);
        output.writeShort(0xffe1);
        output.writeShort(exif.length + 2);
        output.write(exif);
        output.write(jpeg, 2, jpeg.length - 2);
        return bytes.toByteArray();
    }
}
