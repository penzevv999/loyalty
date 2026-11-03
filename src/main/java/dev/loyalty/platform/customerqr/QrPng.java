package dev.loyalty.platform.customerqr;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Map;

import javax.imageio.ImageIO;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

/**
 * Server-side QR image. The payload exists only inside the PNG bytes returned
 * to the current response. ZXing core is local; nothing is fetched to draw the code.
 */
final class QrPng {

    private QrPng() {
    }

    static byte[] encode(String payload) {
        try {
            // One pixel per module, then an integer scale. A forced 320px box
            // stretches modules to fractional widths and some decoders miss the code.
            BitMatrix matrix = new QRCodeWriter().encode(
                    payload,
                    BarcodeFormat.QR_CODE,
                    1,
                    1,
                    Map.of(
                            EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M,
                            EncodeHintType.MARGIN, 4,
                            EncodeHintType.CHARACTER_SET, "UTF-8"));
            int scale = 8;
            BufferedImage image = new BufferedImage(
                    matrix.getWidth() * scale, matrix.getHeight() * scale, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < matrix.getHeight(); y++) {
                for (int x = 0; x < matrix.getWidth(); x++) {
                    int rgb = matrix.get(x, y) ? 0xFF000000 : 0xFFFFFFFF;
                    for (int dy = 0; dy < scale; dy++) {
                        for (int dx = 0; dx < scale; dx++) {
                            image.setRGB(x * scale + dx, y * scale + dy, rgb);
                        }
                    }
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!ImageIO.write(image, "png", out)) {
                throw new IllegalStateException("PNG writer is unavailable");
            }
            return out.toByteArray();
        } catch (WriterException | IOException ex) {
            throw new IllegalStateException("QR image was not created", ex);
        }
    }
}
