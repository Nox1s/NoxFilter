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

package net.elytrium.limbofilter.captcha;

import com.google.common.primitives.Floats;
import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.protocol.MinecraftPacket;
import it.unimi.dsi.fastutil.Pair;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontFormatException;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.LinearGradientPaint;
import java.awt.font.FontRenderContext;
import java.awt.font.TextAttribute;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.imageio.ImageIO;
import net.elytrium.limboapi.api.protocol.packets.data.MapData;
import net.elytrium.limboapi.api.protocol.packets.data.MapPalette;
import net.elytrium.limbofilter.LimboFilter;
import net.elytrium.limbofilter.Settings;
import net.elytrium.limbofilter.cache.captcha.CachedCaptcha;
import net.elytrium.limbofilter.captcha.map.CraftMapCanvas;
import net.elytrium.limbofilter.captcha.painter.CaptchaPainter;
import net.elytrium.limbofilter.captcha.painter.RenderedFont;

public class CaptchaGenerator {

  private static final ThreadLocal<byte[]> SCRATCH_CONVERT_BUFFER = ThreadLocal.withInitial(() -> new byte[MapData.MAP_SIZE]);
  private static final ThreadLocal<byte[]> SCRATCH_ROTATE_BUFFER = ThreadLocal.withInitial(() -> new byte[MapData.MAP_SIZE]);

  private final CaptchaPainter painter;
  private final List<CraftMapCanvas> backplates = new ArrayList<>();
  private final List<RenderedFont> fonts = new ArrayList<>();
  private final List<byte[]> colors = new ArrayList<>();
  private final LimboFilter plugin;
  private final ThreadLocal<CraftMapCanvas> workerCanvas;
  private final AtomicBoolean generating = new AtomicBoolean(false);

  private volatile boolean shutdownRequested;
  private volatile CachedCaptcha cachedCaptcha;
  private volatile ExecutorService coordinatorExecutor;

  public CaptchaGenerator(LimboFilter plugin) {
    this.plugin = plugin;
    if (Settings.IMP.MAIN.FRAMED_CAPTCHA.FRAMED_CAPTCHA_ENABLED) {
      int width = Settings.IMP.MAIN.FRAMED_CAPTCHA.WIDTH;
      int height = Settings.IMP.MAIN.FRAMED_CAPTCHA.HEIGHT;
      this.painter = new CaptchaPainter(MapData.MAP_DIM_SIZE * width, MapData.MAP_DIM_SIZE * height);
      this.workerCanvas = ThreadLocal.withInitial(() -> new CraftMapCanvas(width, height));
    } else {
      this.painter = new CaptchaPainter(MapData.MAP_DIM_SIZE, MapData.MAP_DIM_SIZE);
      this.workerCanvas = ThreadLocal.withInitial(() -> new CraftMapCanvas(1, 1));
    }
  }

  public void initializeGenerator() {
    try {
      for (String backplatePath : Settings.IMP.MAIN.CAPTCHA_GENERATOR.BACKPLATE_PATHS) {
        if (!backplatePath.isEmpty()) {
          BufferedImage loaded = ImageIO.read(this.plugin.getFile(backplatePath));
          if (loaded == null) {
            throw new IllegalArgumentException("Unable to decode backplate image: " + backplatePath);
          }
          CraftMapCanvas craftMapCanvas = this.createCraftMapCanvas();
          craftMapCanvas.drawImage(this.resizeIfNeeded(loaded, this.painter.getWidth(), this.painter.getHeight()), this.painter.getWidth(), this.painter.getHeight());
          this.backplates.add(craftMapCanvas);
        }
      }
    } catch (IOException e) {
      throw new IllegalArgumentException(e);
    }

    if (Settings.IMP.MAIN.CAPTCHA_GENERATOR.SAVE_NUMBER_SPELLING_OUTPUT) {
      int from = (int) Math.pow(10, Settings.IMP.MAIN.CAPTCHA_GENERATOR.LENGTH - 1);
      int to = from * 10;

      try (OutputStream output = new FileOutputStream("number_spelling.txt")) {
        for (int i = from; i < to; i++) {
          String result = this.spellNumber(i);
          output.write(String.format("%d %s%s", i, result, System.lineSeparator()).getBytes(StandardCharsets.UTF_8));
        }
      } catch (IOException e) {
        throw new IllegalArgumentException(e);
      }
    }

    this.fonts.clear();
    float fontSize = (float) Settings.IMP.MAIN.CAPTCHA_GENERATOR.RENDER_FONT_SIZE;
    if (Settings.IMP.MAIN.FRAMED_CAPTCHA.FRAMED_CAPTCHA_ENABLED && Settings.IMP.MAIN.FRAMED_CAPTCHA.AUTOSCALE_FONT) {
      fontSize *= Math.min(Settings.IMP.MAIN.FRAMED_CAPTCHA.WIDTH, Settings.IMP.MAIN.FRAMED_CAPTCHA.HEIGHT);
    }

    Map<TextAttribute, Object> textSettings = Map.of(
        TextAttribute.SIZE, fontSize,
        TextAttribute.STRIKETHROUGH, Settings.IMP.MAIN.CAPTCHA_GENERATOR.STRIKETHROUGH,
        TextAttribute.UNDERLINE, Settings.IMP.MAIN.CAPTCHA_GENERATOR.UNDERLINE
    );

    if (Settings.IMP.MAIN.CAPTCHA_GENERATOR.USE_STANDARD_FONTS) {
      this.fonts.add(this.getRenderedFont(new Font(Font.SANS_SERIF, Font.PLAIN, (int) fontSize).deriveFont(textSettings)));
      this.fonts.add(this.getRenderedFont(new Font(Font.SERIF, Font.PLAIN, (int) fontSize).deriveFont(textSettings)));
      this.fonts.add(this.getRenderedFont(new Font(Font.MONOSPACED, Font.PLAIN, (int) fontSize).deriveFont(textSettings)));
    }

    if (Settings.IMP.MAIN.CAPTCHA_GENERATOR.FONTS_PATH != null) {
      for (String fontFile : Settings.IMP.MAIN.CAPTCHA_GENERATOR.FONTS_PATH) {
        try {
          if (!fontFile.isEmpty()) {
            LimboFilter.getLogger().info("Loading font " + fontFile + ".");
            Font font = Font.createFont(Font.TRUETYPE_FONT, this.plugin.getFile(fontFile));
            GraphicsEnvironment.getLocalGraphicsEnvironment().registerFont(font);
            this.fonts.add(this.getRenderedFont(font.deriveFont(textSettings)));
          }
        } catch (FontFormatException | IOException e) {
          throw new IllegalArgumentException(e);
        }
      }
    }

    if (this.fonts.isEmpty()) {
      throw new IllegalStateException("No captcha fonts configured! Enable use-standard-fonts or specify fonts-path.");
    }

    if (Settings.IMP.MAIN.CAPTCHA_GENERATOR.GRADIENT.GRADIENT_ENABLED) {
      BufferedImage gradientImage = new BufferedImage(this.painter.getWidth(), this.painter.getHeight(), BufferedImage.TYPE_INT_RGB);
      int[] imageData = ((DataBufferInt) gradientImage.getRaster().getDataBuffer()).getData();
      Graphics2D graphics = gradientImage.createGraphics();
      try {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        Settings.MAIN.CAPTCHA_GENERATOR.GRADIENT settings = Settings.IMP.MAIN.CAPTCHA_GENERATOR.GRADIENT;
        Color[] gradientColors = Settings.IMP.MAIN.CAPTCHA_GENERATOR.RGB_COLOR_LIST.stream()
            .map(hex -> Color.decode("#" + hex))
            .toArray(Color[]::new);

        List<Double> fractions = settings.FRACTIONS;
        if (fractions == null || fractions.isEmpty()) {
          double step = 1.0 / gradientColors.length;
          fractions = IntStream.range(0, gradientColors.length).mapToDouble(i -> i * step).boxed().collect(Collectors.toList());
        }
        if (gradientColors.length != fractions.size()) {
          throw new IllegalStateException("The color list and fraction list must contain the same number of elements");
        }

        for (int i = 0; i < settings.GRADIENTS_COUNT; ++i) {
          LinearGradientPaint paint = new LinearGradientPaint(
              (float) settings.START_X + random.nextFloat() * (float) settings.START_X_RANDOMNESS * this.painter.getWidth(),
              (float) settings.START_Y + random.nextFloat() * (float) settings.START_Y_RANDOMNESS * this.painter.getHeight(),
              (float) settings.END_X - random.nextFloat() * (float) settings.END_X_RANDOMNESS * this.painter.getWidth(),
              (float) settings.END_Y - random.nextFloat() * (float) settings.END_Y_RANDOMNESS * this.painter.getHeight(),
              Floats.toArray(fractions),
              gradientColors
          );
          graphics.setPaint(paint);
          graphics.fillRect(0, 0, gradientImage.getWidth(), gradientImage.getHeight());
          this.colors.add(MapPalette.imageToBytes(imageData, new byte[this.painter.getWidth() * this.painter.getHeight()], ProtocolVersion.MAXIMUM_VERSION));
        }
      } finally {
        graphics.dispose();
      }
    } else {
      for (String hex : Settings.IMP.MAIN.CAPTCHA_GENERATOR.RGB_COLOR_LIST) {
        int rgb = Integer.parseUnsignedInt(hex, 16) | 0xFF000000;
        this.colors.add(new byte[]{MapPalette.tryFastMatchColor(rgb, ProtocolVersion.MAXIMUM_VERSION)});
      }
    }

    int totalImages = Math.max(1, Settings.IMP.MAIN.CAPTCHA_GENERATOR.IMAGES_COUNT);
    this.cachedCaptcha = new CachedCaptcha(this.plugin, totalImages);
    this.coordinatorExecutor = Executors.newSingleThreadExecutor(runnable -> {
      Thread thread = new Thread(runnable, "NoxFilter-CaptchaCoordinator");
      thread.setDaemon(true);
      thread.setPriority(Thread.MIN_PRIORITY);
      return thread;
    });
  }

  private CraftMapCanvas createCraftMapCanvas() {
    if (Settings.IMP.MAIN.FRAMED_CAPTCHA.FRAMED_CAPTCHA_ENABLED) {
      return new CraftMapCanvas(Settings.IMP.MAIN.FRAMED_CAPTCHA.WIDTH, Settings.IMP.MAIN.FRAMED_CAPTCHA.HEIGHT);
    }
    return new CraftMapCanvas(1, 1);
  }

  private RenderedFont getRenderedFont(Font font) {
    boolean scaleFont = Settings.IMP.MAIN.FRAMED_CAPTCHA.FRAMED_CAPTCHA_ENABLED && Settings.IMP.MAIN.FRAMED_CAPTCHA.AUTOSCALE_FONT;
    int multiplierX = scaleFont ? Settings.IMP.MAIN.FRAMED_CAPTCHA.WIDTH : 1;
    int multiplierY = scaleFont ? Settings.IMP.MAIN.FRAMED_CAPTCHA.HEIGHT : 1;

    return new RenderedFont(
        font,
        new FontRenderContext(null, true, true),
        Settings.IMP.MAIN.CAPTCHA_GENERATOR.PATTERN.toCharArray(),
        Settings.IMP.MAIN.CAPTCHA_GENERATOR.FONT_LETTER_WIDTH * multiplierX,
        Settings.IMP.MAIN.CAPTCHA_GENERATOR.FONT_LETTER_HEIGHT * multiplierY,
        Settings.IMP.MAIN.CAPTCHA_GENERATOR.FONT_OUTLINE,
        (float) Settings.IMP.MAIN.CAPTCHA_GENERATOR.FONT_OUTLINE_RATE,
        Settings.IMP.MAIN.CAPTCHA_GENERATOR.FONT_OUTLINE_OFFSET_X * multiplierX,
        Settings.IMP.MAIN.CAPTCHA_GENERATOR.FONT_OUTLINE_OFFSET_Y * multiplierY,
        1.35
    );
  }

  private BufferedImage resizeIfNeeded(BufferedImage image, int width, int height) {
    if (image.getWidth() != width || image.getHeight() != height) {
      int imageType = image.getType() == 0 ? BufferedImage.TYPE_INT_ARGB : image.getType();
      BufferedImage resizedImage = new BufferedImage(width, height, imageType);
      Graphics2D graphics = resizedImage.createGraphics();
      try {
        graphics.drawImage(image.getScaledInstance(width, height, Image.SCALE_SMOOTH), 0, 0, null);
      } finally {
        graphics.dispose();
      }
      return resizedImage;
    }
    return image;
  }

  private static byte[] rotateInto(byte[] src, byte[] dest, int quarterTurns) {
    int turns = quarterTurns & 3;
    if (turns == 0) {
      return src;
    }
    int dim = MapData.MAP_DIM_SIZE;
    if (turns == 1) {
      for (int y = 0; y < dim; y++) {
        int dstRow = y * dim;
        int srcCol = dim - 1 - y;
        for (int x = 0; x < dim; x++) {
          dest[dstRow + x] = src[x * dim + srcCol];
        }
      }
    } else if (turns == 2) {
      for (int y = 0; y < dim; y++) {
        int dstRow = y * dim;
        int srcRow = (dim - 1 - y) * dim;
        for (int x = 0; x < dim; x++) {
          dest[dstRow + x] = src[srcRow + (dim - 1 - x)];
        }
      }
    } else {
      for (int y = 0; y < dim; y++) {
        int dstRow = y * dim;
        for (int x = 0; x < dim; x++) {
          dest[dstRow + x] = src[(dim - 1 - x) * dim + y];
        }
      }
    }
    return dest;
  }

  public void generateImages() {
    if (this.shutdownRequested || !this.generating.compareAndSet(false, true)) {
      return;
    }
    ExecutorService coordinator = this.coordinatorExecutor;
    if (coordinator == null || coordinator.isShutdown()) {
      this.generating.set(false);
      return;
    }
    coordinator.execute(this::runBatchedGeneration);
  }

  private void runBatchedGeneration() {
    long startMillis = System.currentTimeMillis();
    CachedCaptcha targetCache = this.cachedCaptcha;
    if (targetCache == null || targetCache.isDisposed()) {
      this.generating.set(false);
      return;
    }

    int totalCount = targetCache.capacity();
    int workers = Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), totalCount));
    int batchSize = Math.max(1, Math.min(Settings.IMP.MAIN.CAPTCHA_GENERATOR.CAPTCHA_BATCH_SIZE, totalCount));
    AtomicInteger workerIdx = new AtomicInteger(0);
    ExecutorService workerPool = Executors.newFixedThreadPool(workers, runnable -> {
      Thread thread = new Thread(runnable, "NoxFilter-CaptchaWorker-" + workerIdx.getAndIncrement());
      thread.setDaemon(true);
      thread.setPriority(Thread.MIN_PRIORITY);
      return thread;
    });

    try {
      for (int batchStart = 0; batchStart < totalCount && !this.shutdownRequested && !targetCache.isDisposed(); batchStart += batchSize) {
        int batchEnd = Math.min(totalCount, batchStart + batchSize);
        int currentBatchCount = batchEnd - batchStart;
        CountDownLatch batchLatch = new CountDownLatch(currentBatchCount);
        ConcurrentLinkedQueue<CaptchaHolder> replacedHolders = new ConcurrentLinkedQueue<>();

        for (int slot = batchStart; slot < batchEnd; slot++) {
          final int targetSlot = slot;
          workerPool.execute(() -> {
            try {
              if (!this.shutdownRequested && !targetCache.isDisposed()) {
                CaptchaHolder created = this.createSlotHolder(targetCache);
                CaptchaHolder evicted = targetCache.putSlot(targetSlot, created);
                if (evicted != null) {
                  replacedHolders.add(evicted);
                }
              }
            } catch (RuntimeException e) {
              LimboFilter.getLogger().error("Failed to generate captcha for slot {}", targetSlot, e);
            } finally {
              batchLatch.countDown();
            }
          });
        }

        batchLatch.await();
        if (!replacedHolders.isEmpty()) {
          this.plugin.scheduleDelayedRelease(replacedHolders);
        }
      }

      CountDownLatch cleanupLatch = new CountDownLatch(workers);
      for (int i = 0; i < workers; i++) {
        workerPool.execute(() -> {
          try {
            this.plugin.getLimboFactory().releasePreparedPacketThread(Thread.currentThread());
            this.workerCanvas.remove();
            SCRATCH_CONVERT_BUFFER.remove();
            SCRATCH_ROTATE_BUFFER.remove();
          } finally {
            cleanupLatch.countDown();
          }
        });
      }
      cleanupLatch.await();

      if (!this.shutdownRequested) {
        LimboFilter.getLogger().info("Captcha pool ({} items) updated in-place in {} ms.", totalCount, System.currentTimeMillis() - startMillis);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      workerPool.shutdownNow();
      this.generating.set(false);
    }
  }

  private CaptchaHolder createSlotHolder(CachedCaptcha targetCache) {
    ThreadLocalRandom random = ThreadLocalRandom.current();
    Pair<String, String> answer = this.randomAnswer(random);

    CraftMapCanvas canvas = this.workerCanvas.get();
    if (this.backplates.isEmpty()) {
      canvas.clear();
    } else {
      canvas.copyFrom(this.backplates.get(random.nextInt(this.backplates.size())));
    }

    RenderedFont font = this.fonts.get(random.nextInt(this.fonts.size()));
    byte[] color = this.colors.get(random.nextInt(this.colors.size()));

    canvas.drawImageCraft(this.painter.drawCaptcha(font, color, answer.key()), this.painter.getWidth(), this.painter.getHeight());

    int tileCount = canvas.getWidth() * canvas.getHeight();
    int[] tileRotations = new int[tileCount];
    if (Settings.IMP.MAIN.FRAMED_CAPTCHA.FRAMED_CAPTCHA_ENABLED) {
      double chance = Settings.IMP.MAIN.FRAMED_CAPTCHA.FRAME_ROTATION_CHANCE;
      for (int i = 0; i < tileCount; i++) {
        if (random.nextDouble() <= chance) {
          tileRotations[i] = random.nextInt(4);
        }
      }
    }

    MinecraftPacket[] packets17;
    if (this.plugin.getLimboFactory().getPrepareMinVersion().compareTo(ProtocolVersion.MINECRAFT_1_7_6) <= 0) {
      packets17 = new MinecraftPacket[MapData.MAP_DIM_SIZE * tileCount];
      for (int mapId = 0; mapId < tileCount; mapId++) {
        MapData[] maps17Data = canvas.getMaps17Data(mapId);
        for (int col = 0; col < MapData.MAP_DIM_SIZE; ++col) {
          packets17[mapId * MapData.MAP_DIM_SIZE + col] = (MinecraftPacket) this.plugin.getPacketFactory().createMapDataPacket(mapId, (byte) 0, maps17Data[col]);
        }
      }
    } else {
      packets17 = new MinecraftPacket[0];
    }

    return targetCache.buildHolder(
        answer.value(),
        packets17,
        tileCount,
        (tileIdx, mapVersion) -> {
          byte[] converted = canvas.convertInto(tileIdx, mapVersion, SCRATCH_CONVERT_BUFFER.get());
          byte[] finalPixels = rotateInto(converted, SCRATCH_ROTATE_BUFFER.get(), tileRotations[tileIdx]);
          return (MinecraftPacket) this.plugin.getPacketFactory().createMapDataPacket(tileIdx, (byte) 0, new MapData(finalPixels));
        },
        mapVersion -> {
          MinecraftPacket[] packets = new MinecraftPacket[tileCount];
          for (int mapId = 0; mapId < tileCount; mapId++) {
            int turns = tileRotations[mapId];
            byte[] heapPixels = new byte[MapData.MAP_SIZE];
            if (turns == 0) {
              canvas.convertInto(mapId, mapVersion, heapPixels);
            } else {
              byte[] temp = canvas.convertInto(mapId, mapVersion, SCRATCH_CONVERT_BUFFER.get());
              rotateInto(temp, heapPixels, turns);
            }
            packets[mapId] = (MinecraftPacket) this.plugin.getPacketFactory().createMapDataPacket(mapId, (byte) 0, new MapData(heapPixels));
          }
          return packets;
        }
    );
  }

  public void shutdown() {
    this.shutdownRequested = true;
    ExecutorService coordinator = this.coordinatorExecutor;
    if (coordinator != null) {
      coordinator.shutdownNow();
    }
    CachedCaptcha current = this.cachedCaptcha;
    this.cachedCaptcha = null;
    if (current != null) {
      current.dispose();
    }
  }

  public CaptchaHolder getNextCaptcha() {
    CachedCaptcha current = this.cachedCaptcha;
    return current == null ? null : current.getNextCaptcha();
  }

  private String spellNumber(int number) {
    StringBuilder result = new StringBuilder();
    Map<String, String> exceptions = Settings.IMP.MAIN.CAPTCHA_GENERATOR.NUMBER_SPELLING_EXCEPTIONS;
    List<List<String>> words = Settings.IMP.MAIN.CAPTCHA_GENERATOR.NUMBER_SPELLING_WORDS;

    int idx = Settings.IMP.MAIN.CAPTCHA_GENERATOR.LENGTH;
    String remaining = String.valueOf(number);

    while (!remaining.isEmpty()) {
      if (exceptions.containsKey(remaining)) {
        result.append(exceptions.get(remaining)).append(' ');
        break;
      }
      idx--;
      int digit = remaining.charAt(0) - '0';
      String word = words.get(idx).get(digit);
      if (word != null && !word.isBlank()) {
        result.append(word).append(' ');
      }
      remaining = remaining.substring(1);
    }
    return result.toString();
  }

  private Pair<String, String> randomAnswer(ThreadLocalRandom random) {
    int length = Settings.IMP.MAIN.CAPTCHA_GENERATOR.LENGTH;
    if (!Settings.IMP.MAIN.CAPTCHA_GENERATOR.NUMBER_SPELLING) {
      String pattern = Settings.IMP.MAIN.CAPTCHA_GENERATOR.PATTERN;
      char[] text = new char[length];
      for (int i = 0; i < length; ++i) {
        text[i] = pattern.charAt(random.nextInt(pattern.length()));
      }
      String answer = new String(text);
      return Pair.of(answer, answer);
    }
    int min = (int) Math.pow(10, length - 1);
    int value = random.nextInt(min, min * 10);
    return Pair.of(this.spellNumber(value), String.valueOf(value));
  }
}
