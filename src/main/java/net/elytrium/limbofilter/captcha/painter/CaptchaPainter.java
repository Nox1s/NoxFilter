/*
 * Copyright (C) 2021 - 2025 Elytrium
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package net.elytrium.limbofilter.captcha.painter;

import com.velocitypowered.api.network.ProtocolVersion;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import net.elytrium.limboapi.api.protocol.packets.data.MapPalette;
import net.elytrium.limbofilter.Settings;

public final class CaptchaPainter {

  private static final int BEZIER_SEGMENTS = 64;

  private final ThreadLocal<byte[][]> buffers;
  private final List<CaptchaEffect> effects = new ArrayList<>(2);
  private final byte[] curvePaletteColors;
  private final int width;
  private final int height;

  public CaptchaPainter(int width, int height) {
    ThreadLocalRandom initRandom = ThreadLocalRandom.current();
    if (Settings.IMP.MAIN.CAPTCHA_GENERATOR.FONT_RIPPLE) {
      RippleEffect.AxisConfig vertical = new RippleEffect.AxisConfig(
          initRandom.nextDouble() * 2 * Math.PI,
          (1 + initRandom.nextDouble() * 2) * Math.PI,
          height / Settings.IMP.MAIN.CAPTCHA_GENERATOR.FONT_RIPPLE_AMPLITUDE_HEIGHT
      );
      RippleEffect.AxisConfig horizontal = new RippleEffect.AxisConfig(
          initRandom.nextDouble() * 2 * Math.PI,
          (2 + initRandom.nextDouble() * 2) * Math.PI,
          width / Settings.IMP.MAIN.CAPTCHA_GENERATOR.FONT_RIPPLE_AMPLITUDE_WIDTH
      );
      this.effects.add(new RippleEffect(vertical, horizontal, width, height));
    }

    this.effects.add(new OutlineEffect(Settings.IMP.MAIN.CAPTCHA_GENERATOR.FONT_OUTLINE_OVERRIDE_RADIUS));

    int copyBuffers = (int) this.effects.stream().filter(CaptchaEffect::shouldCopy).count();
    this.buffers = ThreadLocal.withInitial(() -> new byte[copyBuffers + 1][width * height]);
    this.width = width;
    this.height = height;

    List<String> rawCurveColors = Settings.IMP.MAIN.CAPTCHA_GENERATOR.CURVES_COLORS;
    if (!rawCurveColors.isEmpty()) {
      byte[] parsed = new byte[rawCurveColors.size()];
      for (int i = 0; i < rawCurveColors.size(); i++) {
        int rgb = Integer.parseUnsignedInt(rawCurveColors.get(i), 16) | 0xFF000000;
        parsed[i] = MapPalette.tryFastMatchColor(rgb, ProtocolVersion.MAXIMUM_VERSION);
      }
      this.curvePaletteColors = parsed;
    } else {
      this.curvePaletteColors = new byte[0];
    }
  }

  public byte[] drawCaptcha(RenderedFont font, byte[] foreground, String text) {
    int bufferCnt = 0;
    byte[][] localBuffers = this.buffers.get();
    byte[] image = localBuffers[bufferCnt];
    Arrays.fill(image, MapPalette.TRANSPARENT);
    this.drawText(image, font, foreground, text);

    for (CaptchaEffect effect : this.effects) {
      if (effect.shouldCopy()) {
        byte[] nextImage = localBuffers[++bufferCnt];
        Arrays.fill(nextImage, MapPalette.TRANSPARENT);
        effect.filter(this.width, this.height, image, nextImage);
        image = nextImage;
      } else {
        effect.filter(this.width, this.height, image, image);
      }
    }

    this.drawCurvesOnto(image);
    return image;
  }

  private void drawCurvesOnto(byte[] image) {
    int curvesAmount = Settings.IMP.MAIN.CAPTCHA_GENERATOR.CURVES_AMOUNT;
    int curveSize = Settings.IMP.MAIN.CAPTCHA_GENERATOR.CURVE_SIZE;
    if (this.curvePaletteColors.length == 0 || curvesAmount <= 0 || curveSize <= 0) {
      return;
    }

    ThreadLocalRandom random = ThreadLocalRandom.current();
    byte color = this.curvePaletteColors[random.nextInt(this.curvePaletteColors.length)];
    int radius = Math.max(0, (curveSize - 1) / 2);

    for (int i = 0; i < curvesAmount; ++i) {
      this.rasterizeCubicCurve(image, color, radius, random);
    }
  }

  private void rasterizeCubicCurve(byte[] image, byte color, int radius, ThreadLocalRandom random) {
    double x0;
    double y0;
    double x3;
    double y3;
    if (random.nextBoolean()) {
      x0 = random.nextDouble() * this.width;
      y0 = random.nextDouble() * 0.1 * this.height;
      x3 = random.nextDouble() * this.width;
      y3 = (0.8 + 0.1 * random.nextDouble()) * this.height;
    } else {
      x0 = random.nextDouble() * 0.1 * this.width;
      y0 = random.nextDouble() * this.height;
      x3 = (0.8 + 0.1 * random.nextDouble()) * this.width;
      y3 = random.nextDouble() * this.height;
    }

    double x1 = random.nextDouble() * this.width;
    double y1 = random.nextDouble() * this.height;
    double x2 = random.nextDouble() * this.width;
    double y2 = random.nextDouble() * this.height;

    int prevX = (int) Math.round(x0);
    int prevY = (int) Math.round(y0);
    double invSteps = 1.0 / BEZIER_SEGMENTS;

    for (int step = 1; step <= BEZIER_SEGMENTS; step++) {
      double t = step * invSteps;
      double u = 1.0 - t;
      double b0 = u * u * u;
      double b1 = 3.0 * u * u * t;
      double b2 = 3.0 * u * t * t;
      double b3 = t * t * t;

      int currX = (int) Math.round(b0 * x0 + b1 * x1 + b2 * x2 + b3 * x3);
      int currY = (int) Math.round(b0 * y0 + b1 * y1 + b2 * y2 + b3 * y3);
      this.drawThickLine(image, prevX, prevY, currX, currY, radius, color);
      prevX = currX;
      prevY = currY;
    }
  }

  private void drawThickLine(byte[] image, int x0, int y0, int x1, int y1, int radius, byte color) {
    int dx = Math.abs(x1 - x0);
    int dy = Math.abs(y1 - y0);
    int sx = x0 < x1 ? 1 : -1;
    int sy = y0 < y1 ? 1 : -1;
    int err = dx - dy;

    int cx = x0;
    int cy = y0;
    while (true) {
      this.plotBrush(image, cx, cy, radius, color);
      if (cx == x1 && cy == y1) {
        break;
      }
      int e2 = err << 1;
      if (e2 > -dy) {
        err -= dy;
        cx += sx;
      }
      if (e2 < dx) {
        err += dx;
        cy += sy;
      }
    }
  }

  private void plotBrush(byte[] image, int centerX, int centerY, int radius, byte color) {
    int minY = Math.max(0, centerY - radius);
    int maxY = Math.min(this.height - 1, centerY + radius);
    int minX = Math.max(0, centerX - radius);
    int maxX = Math.min(this.width - 1, centerX + radius);
    for (int py = minY; py <= maxY; py++) {
      int rowOffset = py * this.width;
      for (int px = minX; px <= maxX; px++) {
        image[rowOffset + px] = color;
      }
    }
  }

  private void drawText(byte[] image, RenderedFont font, byte[] colors, String text) {
    boolean scaleFont = Settings.IMP.MAIN.FRAMED_CAPTCHA.FRAMED_CAPTCHA_ENABLED && Settings.IMP.MAIN.FRAMED_CAPTCHA.AUTOSCALE_FONT;
    int multiplierX = scaleFont ? Settings.IMP.MAIN.FRAMED_CAPTCHA.WIDTH : 1;
    int multiplierY = scaleFont ? Settings.IMP.MAIN.FRAMED_CAPTCHA.HEIGHT : 1;

    int offsetX = Settings.IMP.MAIN.CAPTCHA_GENERATOR.LETTER_OFFSET_X * multiplierX;
    int offsetY = Settings.IMP.MAIN.CAPTCHA_GENERATOR.LETTER_OFFSET_Y * multiplierY;
    int cursorX = offsetX;
    int cursorY = offsetY;
    int spacingX = Settings.IMP.MAIN.CAPTCHA_GENERATOR.FONT_LETTER_SPACING_X * multiplierX;
    int spacingY = Settings.IMP.MAIN.CAPTCHA_GENERATOR.FONT_LETTER_SPACING_Y * multiplierY;
    boolean eachWordOnSeparateLine = Settings.IMP.MAIN.CAPTCHA_GENERATOR.EACH_WORD_ON_SEPARATE_LINE;

    for (int idx = 0; idx < text.length(); idx++) {
      char ch = text.charAt(idx);
      RenderedFont.Glyph glyph = font.getGlyph(ch);
      if (glyph == null) {
        throw new IllegalStateException("Missing glyph: " + ch);
      }
      BitSet data = glyph.getGlyphData();
      int glyphWidth = glyph.getWidth();
      int glyphHeight = glyph.getHeight();

      for (int i = 0; i < glyphWidth; ++i) {
        for (int j = 0; j < glyphHeight; ++j) {
          if (data.get(j * glyphWidth + i)) {
            int localX = i + cursorX;
            int localY = j + cursorY;
            if (localX >= 0 && localY >= 0 && localX < this.width && localY < this.height) {
              int pixelIndex = localY * this.width + localX;
              image[pixelIndex] = colors[pixelIndex % colors.length];
            }
          }
        }
      }

      cursorX += spacingX + glyphWidth;
      if (cursorX > this.width - offsetX || (eachWordOnSeparateLine && ch == ' ')) {
        cursorX = offsetX;
        cursorY += spacingY + (glyphHeight / 2);
      }
    }
  }

  public int getWidth() {
    return this.width;
  }

  public int getHeight() {
    return this.height;
  }
}
