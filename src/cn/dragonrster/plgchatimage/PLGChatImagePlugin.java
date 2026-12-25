package cn.dragonrster.plgchatimage;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Display;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.stream.ImageInputStream;
import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Purpur 26.3 / Paper 1.21+ 原生聊天图片与 GIF 动图悬浮预览插件：
 * - 零第三方依赖、零客户端 Mod、零材质包、零背包改动、零 map_*.dat 存档污染；
 * - 基于 Display.Billboard.CENTER 的 4 层同锚点无缝 TextDisplay，在任意视角（水平与俯仰）下始终正对查看玩家；
 * - 固定使用 minecraft:uniform 字体与 U+2588 实心块，结合局部坐标系微偏移消除字距/行距缝隙且严格分层杜绝 Z-fighting；
 * - 动图在异步线程完成 GIF 合成、等比缩放与 RLE 真彩 Component 预烘焙，主线程切帧耗时极低。
 */
public final class PLGChatImagePlugin extends JavaPlugin implements CommandExecutor, Listener {

    private static final int MAX_CACHE_IMAGES = 16;
    private static final int MAX_RECENT_ENTRIES = 24;
    private static final int MAX_DOWNLOAD_BYTES = 8 * 1024 * 1024;
    private static final int MAX_GIF_FRAMES = 36;
    private static final long STATIC_PREVIEW_TICKS = 15L * 20L; // 静态图 15 秒自动关闭
    private static final long ANIM_PREVIEW_TICKS = 22L * 20L;   // 动图 22 秒自动关闭

    // 像素面积预算与单边上限（保留原图比例，兼顾清晰度与客户端帧率/网络带宽）
    private static final int MAX_STATIC_PIXELS = 4096;          // 1:1=64x64, 16:9=85x48
    private static final int MAX_STATIC_SIDE = 96;
    private static final int MAX_COMPACT_STATIC_PIXELS = 1600;  // 1:1=40x40, 16:9=53x30
    private static final int MAX_COMPACT_STATIC_SIDE = 60;
    private static final int MAX_ANIM_PIXELS = 2304;            // 1:1=48x48, 16:9=64x36
    private static final int MAX_ANIM_SIDE = 64;
    private static final int MAX_COMPACT_ANIM_PIXELS = 1024;    // 1:1=32x32, 16:9=42x24
    private static final int MAX_COMPACT_ANIM_SIDE = 48;

    private static final char PIXEL_CHAR = '\u2588'; // FULL BLOCK
    private static final Key FONT_UNIFORM = Key.key("minecraft", "uniform");
    private static final Color CANVAS_BG = new Color(24, 26, 30);
    private static final org.bukkit.Color TRANSPARENT_BG = org.bukkit.Color.fromARGB(0, 0, 0, 0);
    private static final Display.Brightness FULL_BRIGHT = new Display.Brightness(15, 15);

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final AtomicInteger seq = new AtomicInteger(0);
    private final Map<String, ImageEntry> recentImages = Collections.synchronizedMap(
            new LinkedHashMap<>(MAX_RECENT_ENTRIES + 4, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ImageEntry> eldest) {
                    return size() > MAX_RECENT_ENTRIES;
                }
            }
    );

    private final Map<String, RenderedMedia> renderedCache = Collections.synchronizedMap(
            new LinkedHashMap<>(MAX_CACHE_IMAGES + 4, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, RenderedMedia> eldest) {
                    return size() > MAX_CACHE_IMAGES;
                }
            }
    );

    private final Map<UUID, ActivePreview> activePreviews = new ConcurrentHashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        var cmd = getCommand("plgimg");
        if (cmd != null) {
            cmd.setExecutor(this);
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("PLGChatImage v" + getPluginMeta().getVersion()
                + " 已启用（Billboard.CENTER 真彩悬浮静态图 & GIF 动图预览）");
    }

    @Override
    public void onDisable() {
        for (UUID uid : new ArrayList<>(activePreviews.keySet())) {
            closePreview(uid, false);
        }
        activePreviews.clear();
        renderedCache.clear();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            sender.sendMessage(Component.text("用法: /plgimg <view <编号>|show <图片URL>|close>", NamedTextColor.GRAY));
            return true;
        }
        String sub = args[0].toLowerCase();
        switch (sub) {
            case "broadcast" -> handleBroadcast(sender, args);
            case "view" -> handleView(sender, args);
            case "show" -> handleShow(sender, args);
            case "close" -> {
                if (sender instanceof Player p) {
                    closePreview(p.getUniqueId(), true);
                }
            }
            default -> sender.sendMessage(Component.text("未知子命令，用法: /plgimg <view|show|close>", NamedTextColor.RED));
        }
        return true;
    }

    private void handleBroadcast(CommandSender sender, String[] args) {
        if (!(sender instanceof ConsoleCommandSender) && !sender.hasPermission("plgchatimage.broadcast")) {
            sender.sendMessage(Component.text("权限不足。", NamedTextColor.RED));
            return;
        }
        if (args.length < 3) {
            sender.sendMessage(Component.text("用法: /plgimg broadcast <发送者> <图片URL> [附言...]", NamedTextColor.RED));
            return;
        }
        String author = args[1].trim();
        if (author.isEmpty()) author = "QQ群友";
        String url = args[2].trim();
        if (!isSafeHttpUrl(url)) {
            sender.sendMessage(Component.text("无效的图片 URL（仅支持 http/https）。", NamedTextColor.RED));
            return;
        }
        String caption = args.length > 3
                ? String.join(" ", Arrays.copyOfRange(args, 3, args.length)).trim()
                : "";

        String id = "i" + seq.incrementAndGet();
        recentImages.put(id, new ImageEntry(id, author, url, caption));

        // 异步预热下载、动图解帧与真彩组件预烘焙
        preloadRenderedMedia(url);

        boolean looksGif = url.toLowerCase().contains(".gif");
        Component msg = Component.empty()
                .append(Component.text("<" + author + ">", NamedTextColor.GREEN, TextDecoration.UNDERLINED))
                .append(Component.text(caption.isEmpty() ? (looksGif ? " 发送了动图 " : " 发送了图片 ") : " 说: ", NamedTextColor.WHITE));

        if (!caption.isEmpty()) {
            msg = msg.append(Component.text(caption + " ", NamedTextColor.YELLOW));
        }

        Component viewBtn = Component.text("[点击查看]", NamedTextColor.GOLD, TextDecoration.BOLD)
                .clickEvent(ClickEvent.runCommand("/plgimg view " + id))
                .hoverEvent(HoverEvent.showText(Component.text("在眼前展示真彩悬浮预览（始终面向玩家，支持 GIF 动图，下蹲即可关闭）", NamedTextColor.GREEN)));

        Bukkit.broadcast(msg.append(viewBtn));
        sender.sendMessage(Component.text("PLGIMG_OK:" + id, NamedTextColor.GREEN));
    }

    private void handleView(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(Component.text("仅游戏内玩家可预览图片。", NamedTextColor.RED));
            return;
        }
        if (!player.hasPermission("plgchatimage.view")) {
            player.sendMessage(Component.text("你没有查看图片的权限。", NamedTextColor.RED));
            return;
        }
        if (args.length < 2) {
            player.sendMessage(Component.text("缺少图片编号。", NamedTextColor.RED));
            return;
        }
        String id = args[1].trim();
        ImageEntry entry = recentImages.get(id);
        if (entry == null) {
            player.sendMessage(Component.text("该图片预览已过期。", NamedTextColor.GRAY));
            return;
        }
        boolean compact = args.length >= 3 && "1".equals(args[2].trim());
        openPreviewForPlayer(player, entry.url, compact);
    }

    private void handleShow(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(Component.text("仅游戏内玩家可使用此命令。", NamedTextColor.RED));
            return;
        }
        if (!player.hasPermission("plgchatimage.show")) {
            player.sendMessage(Component.text("权限不足。", NamedTextColor.RED));
            return;
        }
        if (args.length < 2 || !isSafeHttpUrl(args[1].trim())) {
            player.sendMessage(Component.text("用法: /plgimg show <http(s)图片URL> [1|2]", NamedTextColor.RED));
            return;
        }
        boolean compact = args.length >= 3 && "1".equals(args[2].trim());
        openPreviewForPlayer(player, args[1].trim(), compact);
    }

    private void openPreviewForPlayer(Player player, String url, boolean compact) {
        player.sendActionBar(Component.text("正在加载高清图片…", NamedTextColor.YELLOW));
        preloadRenderedMedia(url).whenComplete((media, err) -> {
            Bukkit.getScheduler().runTask(this, () -> {
                if (!player.isOnline()) return;
                if (err != null || media == null || media.frames.isEmpty()) {
                    player.sendActionBar(Component.text("图片加载失败", NamedTextColor.RED));
                    return;
                }
                spawnPreviewDisplays(player, media, compact);
            });
        });
    }

    private CompletableFuture<RenderedMedia> preloadRenderedMedia(String url) {
        RenderedMedia cached = renderedCache.get(url);
        if (cached != null) {
            return CompletableFuture.completedFuture(cached);
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(12))
                        .header("User-Agent", "PLGChatImage/1.1.3")
                        .GET()
                        .build();
                HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IllegalStateException("HTTP " + resp.statusCode());
                }
                byte[] body = resp.body();
                if (body == null || body.length == 0 || body.length > MAX_DOWNLOAD_BYTES) {
                    throw new IllegalStateException("Invalid image size");
                }

                List<DecodedFrame> decoded = isGifMagic(body) ? decodeGifFrames(body) : List.of();
                if (decoded.isEmpty()) {
                    BufferedImage raw = ImageIO.read(new ByteArrayInputStream(body));
                    if (raw == null) {
                        throw new IllegalStateException("Unsupported image format");
                    }
                    decoded = List.of(new DecodedFrame(raw, 200));
                }

                // 若 GIF 帧数过多，按步长抽帧并累加延迟保持播放节奏
                List<DecodedFrame> sampled = subsampleFrames(decoded, MAX_GIF_FRAMES);
                boolean animated = sampled.size() > 1;
                BufferedImage ref = sampled.get(0).image;

                int[] normalDim = computeTargetSize(
                        ref.getWidth(),
                        ref.getHeight(),
                        animated ? MAX_ANIM_PIXELS : MAX_STATIC_PIXELS,
                        animated ? MAX_ANIM_SIDE : MAX_STATIC_SIDE
                );
                int[] compactDim = computeTargetSize(
                        ref.getWidth(),
                        ref.getHeight(),
                        animated ? MAX_COMPACT_ANIM_PIXELS : MAX_COMPACT_STATIC_PIXELS,
                        animated ? MAX_COMPACT_ANIM_SIDE : MAX_COMPACT_STATIC_SIDE
                );

                List<BakedFrame> bakedFrames = new ArrayList<>(sampled.size());
                for (DecodedFrame df : sampled) {
                    bakedFrames.add(bakeFrame(df.image, df.delayMs, normalDim[0], normalDim[1], compactDim[0], compactDim[1]));
                }

                RenderedMedia media = new RenderedMedia(normalDim[0], normalDim[1], compactDim[0], compactDim[1], bakedFrames);
                renderedCache.put(url, media);
                return media;
            } catch (Exception e) {
                getLogger().warning("加载图片失败 (" + url + "): " + e.getMessage());
                return null;
            }
        });
    }

    private static boolean isGifMagic(byte[] b) {
        return b.length >= 6
                && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8'
                && (b[4] == '7' || b[4] == '9') && b[5] == 'a';
    }

    /**
     * 使用 JDK 原生 ImageIO GIF Reader 完整合成每一帧（处理偏移、透明通道与 disposalMethod）。
     */
    private static List<DecodedFrame> decodeGifFrames(byte[] bytes) {
        List<DecodedFrame> out = new ArrayList<>();
        Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("gif");
        if (!readers.hasNext()) return out;
        ImageReader reader = readers.next();
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(iis, false);
            int numFrames = reader.getNumImages(true);
            if (numFrames <= 0) return out;

            int screenW = 0;
            int screenH = 0;
            IIOMetadata streamMeta = reader.getStreamMetadata();
            if (streamMeta != null) {
                Node root = streamMeta.getAsTree(streamMeta.getNativeMetadataFormatName());
                Node lsd = findChildNode(root, "LogicalScreenDescriptor");
                if (lsd != null) {
                    screenW = attrInt(lsd, "logicalScreenWidth", 0);
                    screenH = attrInt(lsd, "logicalScreenHeight", 0);
                }
            }

            BufferedImage firstImg = reader.read(0);
            if (screenW <= 0) screenW = firstImg.getWidth();
            if (screenH <= 0) screenH = firstImg.getHeight();
            if (screenW <= 0 || screenH <= 0) return out;

            BufferedImage master = new BufferedImage(screenW, screenH, BufferedImage.TYPE_INT_ARGB);
            Graphics2D mg = master.createGraphics();
            mg.setBackground(new Color(0, 0, 0, 0));
            mg.clearRect(0, 0, screenW, screenH);

            BufferedImage previousSnapshot = null;
            String prevDisposal = "none";
            int prevX = 0, prevY = 0, prevW = 0, prevH = 0;

            int hardCap = Math.min(numFrames, 180);
            for (int i = 0; i < hardCap; i++) {
                BufferedImage frameImg = (i == 0) ? firstImg : reader.read(i);
                IIOMetadata meta = reader.getImageMetadata(i);

                int fx = 0, fy = 0, delayMs = 100;
                String disposal = "none";
                if (meta != null) {
                    Node root = meta.getAsTree(meta.getNativeMetadataFormatName());
                    Node desc = findChildNode(root, "ImageDescriptor");
                    if (desc != null) {
                        fx = attrInt(desc, "imageLeftPosition", 0);
                        fy = attrInt(desc, "imageTopPosition", 0);
                    }
                    Node gce = findChildNode(root, "GraphicControlExtension");
                    if (gce != null) {
                        int delayCs = attrInt(gce, "delayTime", 10);
                        delayMs = delayCs <= 1 ? 100 : delayCs * 10;
                        disposal = attrStr(gce, "disposalMethod", "none");
                    }
                }

                if ("restoreToBackgroundColor".equals(prevDisposal)) {
                    mg.setComposite(AlphaComposite.Clear);
                    mg.fillRect(prevX, prevY, prevW, prevH);
                    mg.setComposite(AlphaComposite.SrcOver);
                } else if ("restoreToPrevious".equals(prevDisposal) && previousSnapshot != null) {
                    mg.setComposite(AlphaComposite.Src);
                    mg.drawImage(previousSnapshot, 0, 0, null);
                    mg.setComposite(AlphaComposite.SrcOver);
                }

                if ("restoreToPrevious".equals(disposal)) {
                    previousSnapshot = copyArgb(master);
                }

                mg.setComposite(AlphaComposite.SrcOver);
                mg.drawImage(frameImg, fx, fy, null);

                BufferedImage flattened = new BufferedImage(screenW, screenH, BufferedImage.TYPE_INT_RGB);
                Graphics2D fg = flattened.createGraphics();
                fg.setColor(CANVAS_BG);
                fg.fillRect(0, 0, screenW, screenH);
                fg.drawImage(master, 0, 0, null);
                fg.dispose();

                out.add(new DecodedFrame(flattened, Math.max(100, Math.min(800, delayMs))));

                prevDisposal = disposal;
                prevX = fx;
                prevY = fy;
                prevW = frameImg.getWidth();
                prevH = frameImg.getHeight();
            }
            mg.dispose();
        } catch (Exception ignored) {
            return out;
        } finally {
            reader.dispose();
        }
        return out;
    }

    private static List<DecodedFrame> subsampleFrames(List<DecodedFrame> frames, int maxCount) {
        if (frames.size() <= maxCount) return frames;
        List<DecodedFrame> res = new ArrayList<>(maxCount);
        double step = (double) frames.size() / maxCount;
        for (int i = 0; i < maxCount; i++) {
            int start = (int) Math.floor(i * step);
            int end = Math.min(frames.size(), (int) Math.floor((i + 1) * step));
            if (end <= start) end = Math.min(frames.size(), start + 1);
            int totalDelay = 0;
            for (int k = start; k < end; k++) {
                totalDelay += frames.get(k).delayMs;
            }
            res.add(new DecodedFrame(frames.get(start).image, Math.max(100, Math.min(800, totalDelay))));
        }
        return res;
    }

    private static int[] computeTargetSize(int srcW, int srcH, int maxPixels, int maxSide) {
        int w = Math.max(1, srcW);
        int h = Math.max(1, srcH);
        double areaScale = Math.sqrt((double) maxPixels / ((double) w * (double) h));
        double sideScale = (double) maxSide / Math.max(w, h);
        double scale = Math.min(1.0, Math.min(areaScale, sideScale));
        int outW = Math.max(1, Math.min(maxSide, (int) Math.round(w * scale)));
        int outH = Math.max(1, Math.min(maxSide, (int) Math.round(h * scale)));
        while ((long) outW * outH > maxPixels && (outW > 1 || outH > 1)) {
            if (outW >= outH && outW > 1) {
                outW--;
            } else if (outH > 1) {
                outH--;
            }
        }
        return new int[]{outW, outH};
    }

    private static BakedFrame bakeFrame(BufferedImage src, int delayMs, int normalW, int normalH, int compactW, int compactH) {
        BufferedImage normalImg = downscaleQuality(src, normalW, normalH);
        BufferedImage compactImg = (normalW == compactW && normalH == compactH)
                ? normalImg
                : downscaleQuality(normalImg, compactW, compactH);
        Component normalComp = buildFrameComponent(normalImg);
        Component compactComp = (compactImg == normalImg) ? normalComp : buildFrameComponent(compactImg);
        int delayTicks = (int) Math.max(2, Math.min(20, Math.round(delayMs / 50.0)));
        return new BakedFrame(normalComp, compactComp, delayTicks);
    }

    /**
     * 多步渐进缩图（防止大图直接单步缩放产生锯齿），并在第一步合成至暗灰底色保证透明图清晰可读。
     */
    private static BufferedImage downscaleQuality(BufferedImage src, int targetW, int targetH) {
        int curW = src.getWidth();
        int curH = src.getHeight();

        BufferedImage current = new BufferedImage(curW, curH, BufferedImage.TYPE_INT_RGB);
        Graphics2D initG = current.createGraphics();
        try {
            initG.setColor(CANVAS_BG);
            initG.fillRect(0, 0, curW, curH);
            initG.drawImage(src, 0, 0, null);
        } finally {
            initG.dispose();
        }

        if (curW == targetW && curH == targetH) {
            return current;
        }

        while (curW / 2 >= targetW || curH / 2 >= targetH) {
            int nextW = (curW / 2 >= targetW) ? Math.max(targetW, curW / 2) : curW;
            int nextH = (curH / 2 >= targetH) ? Math.max(targetH, curH / 2) : curH;
            BufferedImage step = new BufferedImage(nextW, nextH, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = step.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g.drawImage(current, 0, 0, nextW, nextH, null);
            } finally {
                g.dispose();
            }
            current = step;
            curW = nextW;
            curH = nextH;
        }

        if (curW == targetW && curH == targetH) {
            return current;
        }

        BufferedImage out = new BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.drawImage(current, 0, 0, targetW, targetH, null);
        } finally {
            g.dispose();
        }
        return out;
    }

    /**
     * 将位图编码为 minecraft:uniform 字体的真彩 U+2588 网格，并做同行游程合并（RLE）压缩网络包体积。
     */
    private static Component buildFrameComponent(BufferedImage img) {
        int w = img.getWidth();
        int h = img.getHeight();
        TextComponent.Builder root = Component.text().font(FONT_UNIFORM);
        StringBuilder run = new StringBuilder(w + 1);

        for (int y = 0; y < h; y++) {
            int runRgb = -1;
            run.setLength(0);
            for (int x = 0; x < w; x++) {
                // 轻度量化低 2 位（保留 262,144 色），肉眼无差别且显著提高同行 RLE 合并率
                int rgb = img.getRGB(x, y) & 0x00FCFCFC;
                if (rgb == runRgb) {
                    run.append(PIXEL_CHAR);
                } else {
                    if (run.length() > 0) {
                        root.append(Component.text(run.toString(), TextColor.color(runRgb)));
                        run.setLength(0);
                    }
                    runRgb = rgb;
                    run.append(PIXEL_CHAR);
                }
            }
            if (y < h - 1) {
                run.append('\n');
            }
            if (run.length() > 0) {
                root.append(Component.text(run.toString(), TextColor.color(runRgb)));
            }
        }
        return root.build();
    }

    private static BufferedImage copyArgb(BufferedImage src) {
        BufferedImage copy = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = copy.createGraphics();
        g.drawImage(src, 0, 0, null);
        g.dispose();
        return copy;
    }

    private static Node findChildNode(Node parent, String name) {
        if (parent == null) return null;
        for (Node c = parent.getFirstChild(); c != null; c = c.getNextSibling()) {
            if (name.equalsIgnoreCase(c.getNodeName())) return c;
        }
        return null;
    }

    private static int attrInt(Node node, String attr, int def) {
        NamedNodeMap map = node.getAttributes();
        if (map == null) return def;
        Node n = map.getNamedItem(attr);
        if (n == null) return def;
        try {
            return Integer.parseInt(n.getNodeValue());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String attrStr(Node node, String attr, String def) {
        NamedNodeMap map = node.getAttributes();
        if (map == null) return def;
        Node n = map.getNamedItem(attr);
        return n != null && n.getNodeValue() != null ? n.getNodeValue() : def;
    }

    /**
     * 在玩家视线上方生成 4 层同锚点 Billboard.CENTER TextDisplay：
     * - 所有层共享完全相同的锚点 Location，rotation 归零，开启 Display.Billboard.CENTER；
     * - Minecraft 渲染管线先执行 Billboard.CENTER 朝向旋转（局部 +X 向右、+Y 向上、+Z 朝向镜头），
     *   再在局部坐标系内应用每层的 Transformation.translation；
     * - 因此无论玩家从任何水平/俯仰角度或走位观察，4 层始终刚性同步转向镜头，绝不错位；
     * - 4 层按 0.003m Z 间距严格前后排布，前层遮挡后层 0.005 像素的微小叠边，实现零缝隙、零串色、零 Z-fighting。
     */
    private void spawnPreviewDisplays(Player player, RenderedMedia media, boolean compact) {
        closePreview(player.getUniqueId(), false);

        World world = player.getWorld();
        Location eye = player.getEyeLocation();
        Vector dir = eye.getDirection().normalize();

        double idealDist = compact ? 2.0 : 2.6;
        double actualDist = idealDist;
        RayTraceResult hit = world.rayTraceBlocks(eye, dir, idealDist, FluidCollisionMode.NEVER, true);
        if (hit != null && hit.getHitPosition() != null) {
            double hitDist = hit.getHitPosition().distance(eye.toVector());
            actualDist = Math.max(0.65, Math.min(idealDist, hitDist - 0.30));
        }

        Location anchor = eye.clone().add(dir.multiply(actualDist));
        anchor.setYaw(0.0f);
        anchor.setPitch(0.0f);

        int width = compact ? media.compactW : media.normalW;
        int height = compact ? media.compactH : media.normalH;

        float baseMaxSpan = compact ? 1.25f : 2.10f;
        float distRatio = (float) (actualDist / idealDist);
        float maxSpan = Math.max(0.55f, baseMaxSpan * distRatio);
        float pixelSize = maxSpan / Math.max(width, height);
        float worldH = height * pixelSize;

        // minecraft:uniform 下 U+2588 水平步进 5 GUI px（实体 4px + 1px 缝隙），TextDisplay 行高 10 GUI px（实体 8px + 2px 缝隙），
        // 缩放系数 0.025 block/GUI px -> 单位缩放下每格宽 0.125 block、高 0.250 block。
        float scaleX = pixelSize / 0.125f;
        float scaleY = pixelSize / 0.250f;
        float baseY = -0.5f * worldH;       // TextDisplay 默认底边居中锚定，向下平移半高使其以图像中心为旋转枢轴
        float gapX = 0.205f * pixelSize;    // 沿局部 +X（屏幕右）微移填补 1/5 字距缝隙
        float gapY = -0.205f * pixelSize;   // 沿局部 -Y（屏幕下）微移填补 2/10 行距缝隙

        float[][] layerOffsets = new float[][]{
                {0.0f, baseY, 0.000f},
                {gapX, baseY, -0.003f},
                {0.0f, baseY + gapY, -0.006f},
                {gapX, baseY + gapY, -0.009f}
        };

        BakedFrame firstFrame = media.frames.get(0);
        Component initialComp = compact ? firstFrame.compactComponent : firstFrame.normalComponent;
        List<TextDisplay> spawned = new ArrayList<>(layerOffsets.length);

        try {
            for (float[] offset : layerOffsets) {
                final Transformation transform = new Transformation(
                        new Vector3f(offset[0], offset[1], offset[2]),
                        new Quaternionf(),
                        new Vector3f(scaleX, scaleY, 1.0f),
                        new Quaternionf()
                );
                TextDisplay display = world.spawn(anchor, TextDisplay.class, td -> {
                    td.setVisibleByDefault(false);
                    td.setPersistent(false);
                    td.setInvulnerable(true);
                    td.setSilent(true);
                    td.setRotation(0.0f, 0.0f);
                    td.setBillboard(Display.Billboard.CENTER);
                    td.setBrightness(FULL_BRIGHT);
                    td.setShadowRadius(0.0f);
                    td.setShadowStrength(0.0f);
                    td.setViewRange(0.5f);
                    td.setLineWidth(100000);
                    td.setAlignment(TextDisplay.TextAlignment.CENTER);
                    td.setShadowed(false);
                    td.setSeeThrough(false);
                    td.setDefaultBackground(false);
                    td.setBackgroundColor(TRANSPARENT_BG);
                    td.setTextOpacity((byte) -1);
                    td.setInterpolationDuration(0);
                    td.setTeleportDuration(0);
                    td.setTransformation(transform);
                    td.text(initialComp);
                });
                player.showEntity(this, display);
                spawned.add(display);
            }
        } catch (Exception e) {
            for (TextDisplay td : spawned) {
                if (td != null && !td.isDead()) {
                    td.remove();
                }
            }
            spawned.clear();
            getLogger().warning("生成悬浮图片展示实体失败: " + e.getMessage());
        }

        if (spawned.isEmpty()) {
            player.sendActionBar(Component.text("当前位置无法展开预览，请重试", NamedTextColor.RED));
            return;
        }

        UUID uid = player.getUniqueId();
        boolean isAnimated = media.frames.size() > 1;
        long ttlTicks = isAnimated ? ANIM_PREVIEW_TICKS : STATIC_PREVIEW_TICKS;

        BukkitTask animTask = null;
        if (isAnimated) {
            final int totalFrames = media.frames.size();
            final int[] state = new int[]{0, Math.max(2, firstFrame.delayTicks)};
            animTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
                if (!player.isOnline() || !activePreviews.containsKey(uid)) return;
                state[1] -= 1;
                if (state[1] > 0) return;
                int nextIdx = (state[0] + 1) % totalFrames;
                BakedFrame nextFrame = media.frames.get(nextIdx);
                state[0] = nextIdx;
                state[1] = Math.max(2, nextFrame.delayTicks);
                Component nextComp = compact ? nextFrame.compactComponent : nextFrame.normalComponent;
                for (TextDisplay td : spawned) {
                    if (td != null && !td.isDead()) {
                        td.text(nextComp);
                    }
                }
            }, 2L, 1L);
        }

        BukkitTask expireTask = Bukkit.getScheduler().runTaskLater(this, () -> closePreview(uid, false), ttlTicks);
        activePreviews.put(uid, new ActivePreview(spawned, player.getLocation().clone(), expireTask, animTask));

        String resLabel = width + "x" + height;
        String kindLabel = isAnimated
                ? ("高清动图 (" + resLabel + " · " + media.frames.size() + "帧)")
                : ("高清图 (" + resLabel + ")");
        long ttlSec = ttlTicks / 20L;
        player.sendActionBar(Component.text(
                "正在预览" + kindLabel + " · 始终面向视角 · 按 Shift 下蹲或走开即可关闭（" + ttlSec + "秒自动关闭）",
                NamedTextColor.GREEN
        ));
    }

    private void closePreview(UUID uid, boolean notify) {
        ActivePreview prev = activePreviews.remove(uid);
        if (prev == null) return;
        if (prev.animTask != null) {
            prev.animTask.cancel();
        }
        if (prev.expireTask != null) {
            prev.expireTask.cancel();
        }
        for (TextDisplay td : prev.displays) {
            if (td != null && !td.isDead()) {
                td.remove();
            }
        }
        if (notify) {
            Player p = Bukkit.getPlayer(uid);
            if (p != null && p.isOnline()) {
                p.sendActionBar(Component.text("已关闭图片预览", NamedTextColor.GRAY));
            }
        }
    }

    @EventHandler
    public void onSneak(PlayerToggleSneakEvent event) {
        if (event.isSneaking() && activePreviews.containsKey(event.getPlayer().getUniqueId())) {
            closePreview(event.getPlayer().getUniqueId(), true);
        }
    }

    @EventHandler
    public void onMove(PlayerMoveEvent event) {
        ActivePreview prev = activePreviews.get(event.getPlayer().getUniqueId());
        if (prev == null) return;
        Location to = event.getTo();
        if (to == null || !to.getWorld().equals(prev.origin.getWorld())) {
            closePreview(event.getPlayer().getUniqueId(), false);
            return;
        }
        if (to.distanceSquared(prev.origin) > 25.0) {
            closePreview(event.getPlayer().getUniqueId(), false);
        }
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        closePreview(event.getPlayer().getUniqueId(), false);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        closePreview(event.getPlayer().getUniqueId(), false);
    }

    private static boolean isSafeHttpUrl(String url) {
        if (url == null || url.length() > 1024) return false;
        String low = url.toLowerCase();
        return low.startsWith("http://") || low.startsWith("https://");
    }

    private record ImageEntry(String id, String author, String url, String caption) {}

    private record DecodedFrame(BufferedImage image, int delayMs) {}

    private record BakedFrame(Component normalComponent, Component compactComponent, int delayTicks) {}

    private record RenderedMedia(int normalW, int normalH, int compactW, int compactH, List<BakedFrame> frames) {}

    private record ActivePreview(List<TextDisplay> displays, Location origin, BukkitTask expireTask, BukkitTask animTask) {}
}
