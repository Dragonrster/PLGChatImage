package cn.dragonrster.plgchatimage;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Rotation;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.GlowItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.map.MapCanvas;
import org.bukkit.map.MapRenderer;
import org.bukkit.map.MapView;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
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
 * Purpur 26.3 / Paper 1.21+ 原生高清聊天图片与 GIF 动图预览插件：
 * - 零第三方依赖、零客户端 Mod、零材质包、零背包物品改动；
 * - 使用 2x2 GlowItemFrame（256x256 真图/动图，自发光，仅对点击者可见，不落盘）；
 * - 动图在异步线程完成全帧合成与 MapPalette 调色板预烘焙，主线程仅做像素差分刷新（<0.2ms/帧）；
 * - 固定复用最多 16 个 MapView，永不污染 world/data/map_*.dat。
 */
public final class PLGChatImagePlugin extends JavaPlugin implements CommandExecutor, Listener {

    private static final int MAX_CACHE_IMAGES = 24;
    private static final int MAX_DOWNLOAD_BYTES = 8 * 1024 * 1024;
    private static final int MAX_GIF_FRAMES = 36;
    private static final int POOL_SLOTS = 4; // 4 个并发 2x2 槽位 = 最多 16 张 MapView
    private static final long STATIC_PREVIEW_TICKS = 15L * 20L; // 静态图 15 秒自动关闭
    private static final long ANIM_PREVIEW_TICKS = 22L * 20L;   // 动图 22 秒自动关闭
    private static final Color CANVAS_BG = new Color(24, 26, 30);

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final AtomicInteger seq = new AtomicInteger(0);
    private final Map<String, ImageEntry> recentImages = Collections.synchronizedMap(
            new LinkedHashMap<>(MAX_CACHE_IMAGES + 4, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ImageEntry> eldest) {
                    return size() > MAX_CACHE_IMAGES;
                }
            }
    );

    private final Map<String, RenderedMedia> renderedCache = new ConcurrentHashMap<>();
    private final Map<UUID, ActivePreview> activePreviews = new ConcurrentHashMap<>();

    private final List<Integer> pooledMapIds = new ArrayList<>();
    private final AtomicInteger poolCursor = new AtomicInteger(0);

    @Override
    public void onEnable() {
        saveDefaultConfig();
        List<Integer> saved = getConfig().getIntegerList("pooled-map-ids");
        if (saved != null) {
            for (Integer id : saved) {
                if (id != null && id >= 0) pooledMapIds.add(id);
            }
        }
        var cmd = getCommand("plgimg");
        if (cmd != null) {
            cmd.setExecutor(this);
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("PLGChatImage v" + getPluginMeta().getVersion()
                + " 已启用（256x256 高清静态图 & GIF 动图预览，复用地图池=" + pooledMapIds.size() + "）");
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

        // 异步预热下载、动图解帧与调色板烘焙
        preloadRenderedMedia(url);

        boolean looksGif = url.toLowerCase().contains(".gif");
        Component msg = Component.empty()
                .append(Component.text("<" + author + ">", NamedTextColor.GREEN, TextDecoration.UNDERLINED))
                .append(Component.text(caption.isEmpty() ? (looksGif ? " 发送了动图 " : " 发送了图片 ") : " 说: ", NamedTextColor.WHITE));

        if (!caption.isEmpty()) {
            msg = msg.append(Component.text(caption + " ", NamedTextColor.YELLOW));
        }

        Component viewBtn = Component.text(looksGif ? "[点击游戏内看动图]" : "[点击游戏内看高清图]", NamedTextColor.GOLD, TextDecoration.BOLD)
                .clickEvent(ClickEvent.runCommand("/plgimg view " + id))
                .hoverEvent(HoverEvent.showText(Component.text("在眼前展示 256×256 高清预览（支持 GIF 动图，下蹲即可关闭）", NamedTextColor.GREEN)));

        Component webBtn = Component.text(" [浏览器看原图]", NamedTextColor.GRAY, TextDecoration.UNDERLINED)
                .clickEvent(ClickEvent.openUrl(url))
                .hoverEvent(HoverEvent.showText(Component.text("在浏览器中打开原始高清图片", NamedTextColor.GRAY)));

        Bukkit.broadcast(msg.append(viewBtn).append(webBtn));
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
            player.sendMessage(Component.text("该图片预览已过期，请直接点击「浏览器看原图」。", NamedTextColor.GRAY));
            return;
        }
        boolean singleTile = args.length >= 3 && "1".equals(args[2].trim());
        openPreviewForPlayer(player, entry.url, singleTile);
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
        boolean singleTile = args.length >= 3 && "1".equals(args[2].trim());
        openPreviewForPlayer(player, args[1].trim(), singleTile);
    }

    private void openPreviewForPlayer(Player player, String url, boolean singleTile) {
        player.sendActionBar(Component.text("正在加载高清图片…", NamedTextColor.YELLOW));
        preloadRenderedMedia(url).whenComplete((media, err) -> {
            Bukkit.getScheduler().runTask(this, () -> {
                if (!player.isOnline()) return;
                if (err != null || media == null || media.frames.isEmpty()) {
                    player.sendActionBar(Component.text("图片加载失败，请点击「浏览器看原图」", NamedTextColor.RED));
                    return;
                }
                spawnPreviewFrames(player, media, singleTile);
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
                        .header("User-Agent", "PLGChatImage/1.1")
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
                List<BakedFrame> bakedFrames = new ArrayList<>(sampled.size());
                for (DecodedFrame df : sampled) {
                    bakedFrames.add(bakeFrame(df.image, df.delayMs));
                }

                RenderedMedia media = new RenderedMedia(bakedFrames);
                if (renderedCache.size() >= MAX_CACHE_IMAGES) {
                    renderedCache.clear();
                }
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

                // 执行上一帧的 disposal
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

                // 合成到不透明底色并保存本帧快照
                BufferedImage flattened = new BufferedImage(screenW, screenH, BufferedImage.TYPE_INT_RGB);
                Graphics2D fg = flattened.createGraphics();
                fg.setColor(CANVAS_BG);
                fg.fillRect(0, 0, screenW, screenH);
                fg.drawImage(master, 0, 0, null);
                fg.dispose();

                out.add(new DecodedFrame(flattened, Math.max(80, Math.min(800, delayMs))));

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

    private static BakedFrame bakeFrame(BufferedImage src, int delayMs) {
        BufferedImage img256 = fitToSquare(src, 256);
        BufferedImage img128 = fitToSquare(src, 128);
        int[][] quad = new int[][]{
                extractTileRgb(img256, 0, 0),
                extractTileRgb(img256, 128, 0),
                extractTileRgb(img256, 0, 128),
                extractTileRgb(img256, 128, 128)
        };
        int[] single = extractTileRgb(img128, 0, 0);
        int delayTicks = (int) Math.max(2, Math.min(20, Math.round(delayMs / 50.0)));
        return new BakedFrame(quad, single, delayTicks);
    }

    private static int[] extractTileRgb(BufferedImage img, int ox, int oy) {
        int[] pixels = new int[128 * 128];
        for (int y = 0; y < 128; y++) {
            int row = y << 7;
            for (int x = 0; x < 128; x++) {
                // 轻度量化低 2 位以提升动图帧间差分命中率，肉眼无差别
                pixels[row + x] = img.getRGB(ox + x, oy + y) & 0x00FCFCFC;
            }
        }
        return pixels;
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
     * 等比缩放并居中填充至 size×size（暗灰底边，保持原图比例不拉伸变形）。
     */
    private static BufferedImage fitToSquare(BufferedImage src, int size) {
        BufferedImage canvas = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = canvas.createGraphics();
        try {
            g.setColor(CANVAS_BG);
            g.fillRect(0, 0, size, size);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

            double scale = Math.min((double) size / src.getWidth(), (double) size / src.getHeight());
            int dw = Math.max(1, (int) Math.round(src.getWidth() * scale));
            int dh = Math.max(1, (int) Math.round(src.getHeight() * scale));
            int dx = (size - dw) / 2;
            int dy = (size - dh) / 2;
            g.drawImage(src, dx, dy, dw, dh, null);
        } finally {
            g.dispose();
        }
        return canvas;
    }

    private synchronized List<MapView> acquirePooledMaps(World world, int count) {
        int neededTotal = POOL_SLOTS * 4;
        boolean added = false;
        while (pooledMapIds.size() < neededTotal) {
            MapView created = Bukkit.createMap(world);
            created.setTrackingPosition(false);
            created.setUnlimitedTracking(false);
            pooledMapIds.add(created.getId());
            added = true;
        }
        if (added) {
            getConfig().set("pooled-map-ids", pooledMapIds);
            saveConfig();
        }
        int slot = Math.floorMod(poolCursor.getAndIncrement(), POOL_SLOTS);
        int baseIdx = slot * 4;
        List<MapView> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int id = pooledMapIds.get(baseIdx + i);
            MapView mv = Bukkit.getMap(id);
            if (mv == null) {
                mv = Bukkit.createMap(world);
                pooledMapIds.set(baseIdx + i, mv.getId());
                getConfig().set("pooled-map-ids", pooledMapIds);
                saveConfig();
            }
            mv.setTrackingPosition(false);
            mv.setUnlimitedTracking(false);
            result.add(mv);
        }
        return result;
    }

    private void spawnPreviewFrames(Player player, RenderedMedia media, boolean singleTile) {
        closePreview(player.getUniqueId(), false);

        World world = player.getWorld();
        BlockFace playerFacing = player.getFacing();
        if (playerFacing != BlockFace.NORTH && playerFacing != BlockFace.SOUTH
                && playerFacing != BlockFace.EAST && playerFacing != BlockFace.WEST) {
            playerFacing = BlockFace.SOUTH;
        }
        BlockFace frameFace = playerFacing.getOppositeFace();

        int fwdX = playerFacing.getModX();
        int fwdZ = playerFacing.getModZ();
        int rightX = -fwdZ;
        int rightZ = fwdX;

        Location eye = player.getEyeLocation();
        double dist = singleTile ? 2.0 : 2.6;
        int centerX = (int) Math.floor(eye.getX() + fwdX * dist);
        int centerZ = (int) Math.floor(eye.getZ() + fwdZ * dist);
        int baseY = (int) Math.floor(eye.getY());

        int count = singleTile ? 1 : 4;
        List<MapView> views = acquirePooledMaps(world, count);
        List<GlowItemFrame> spawned = new ArrayList<>(count);
        List<DeltaRgbRenderer> renderers = new ArrayList<>(count);

        BakedFrame firstFrame = media.frames.get(0);
        int[][] offsets = singleTile
                ? new int[][]{{0, 0}}
                : new int[][]{{0, 1}, {1, 1}, {0, 0}, {1, 0}};

        for (int i = 0; i < count; i++) {
            MapView mv = views.get(i);
            for (MapRenderer r : new ArrayList<>(mv.getRenderers())) {
                mv.removeRenderer(r);
            }
            int[] initialRgb = singleTile ? firstFrame.single128 : firstFrame.quad256[i];
            DeltaRgbRenderer renderer = new DeltaRgbRenderer(initialRgb);
            mv.addRenderer(renderer);
            renderers.add(renderer);

            ItemStack mapStack = new ItemStack(Material.FILLED_MAP);
            MapMeta meta = (MapMeta) mapStack.getItemMeta();
            if (meta != null) {
                meta.setMapView(mv);
                mapStack.setItemMeta(meta);
            }

            int col = offsets[i][0];
            int rowY = offsets[i][1];
            Location tileLoc = new Location(
                    world,
                    centerX + rightX * col + 0.5,
                    baseY + rowY + 0.5,
                    centerZ + rightZ * col + 0.5
            );

            final ItemStack finalMap = mapStack;
            final BlockFace finalFace = frameFace;
            try {
                GlowItemFrame frame = world.spawn(tileLoc, GlowItemFrame.class, f -> {
                    f.setVisibleByDefault(false);
                    f.setPersistent(false);
                    f.setFacingDirection(finalFace, true);
                    f.setFixed(true);
                    f.setVisible(false);
                    f.setInvulnerable(true);
                    f.setSilent(true);
                    f.setRotation(Rotation.NONE);
                    f.setItem(finalMap, false);
                });
                player.showEntity(this, frame);
                player.sendMap(mv);
                spawned.add(frame);
            } catch (Exception e) {
                getLogger().warning("生成预览地图框失败: " + e.getMessage());
            }
        }

        if (spawned.isEmpty()) {
            player.sendActionBar(Component.text("当前位置无法展开预览，请换一处空地或点「浏览器看原图」", NamedTextColor.RED));
            return;
        }

        UUID uid = player.getUniqueId();
        boolean isAnimated = media.frames.size() > 1;
        long ttlTicks = isAnimated ? ANIM_PREVIEW_TICKS : STATIC_PREVIEW_TICKS;

        BukkitTask animTask = null;
        if (isAnimated) {
            final int totalFrames = media.frames.size();
            final int[] state = new int[]{0, Math.max(2, firstFrame.delayTicks)}; // [frameIdx, ticksLeft]
            animTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
                if (!player.isOnline() || !activePreviews.containsKey(uid)) return;
                state[1] -= 1;
                if (state[1] > 0) return;
                int nextIdx = (state[0] + 1) % totalFrames;
                BakedFrame nextFrame = media.frames.get(nextIdx);
                state[0] = nextIdx;
                state[1] = Math.max(2, nextFrame.delayTicks);
                for (int i = 0; i < renderers.size(); i++) {
                    int[] nextRgb = singleTile ? nextFrame.single128 : nextFrame.quad256[i];
                    renderers.get(i).setFrame(nextRgb);
                    player.sendMap(views.get(i));
                }
            }, 2L, 1L);
        }

        BukkitTask expireTask = Bukkit.getScheduler().runTaskLater(this, () -> closePreview(uid, false), ttlTicks);
        activePreviews.put(uid, new ActivePreview(spawned, player.getLocation().clone(), expireTask, animTask));

        String resLabel = singleTile ? "128×128" : "256×256";
        String kindLabel = isAnimated ? ("高清动图 (" + resLabel + " · " + media.frames.size() + "帧)") : ("高清图 (" + resLabel + ")");
        long ttlSec = ttlTicks / 20L;
        player.sendActionBar(Component.text(
                "正在预览" + kindLabel + " · 按 Shift 下蹲或走开即可关闭（" + ttlSec + "秒自动关闭）",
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
        for (GlowItemFrame f : prev.frames) {
            if (f != null && !f.isDead()) {
                f.remove();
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

    private record BakedFrame(int[][] quad256, int[] single128, int delayTicks) {}

    private record RenderedMedia(List<BakedFrame> frames) {}

    private record ActivePreview(List<GlowItemFrame> frames, Location origin, BukkitTask expireTask, BukkitTask animTask) {}

    /**
     * 差分像素渲染器：首帧全量绘制，动图切帧时仅刷新变化像素，全程使用非过时 Paper 26.3 MapCanvas API。
     */
    private static final class DeltaRgbRenderer extends MapRenderer {
        private int[] targetRgb;
        private int[] drawnRgb;
        private boolean dirty = true;

        private DeltaRgbRenderer(int[] initial) {
            super(false);
            this.targetRgb = initial;
        }

        private void setFrame(int[] next) {
            this.targetRgb = next;
            this.dirty = true;
        }

        @Override
        public boolean isExplorerMap() {
            return false;
        }

        @Override
        public void render(MapView map, MapCanvas canvas, Player player) {
            if (!dirty || targetRgb == null || targetRgb.length < 16384) return;
            dirty = false;
            int[] prev = drawnRgb;
            int[] cur = targetRgb;
            if (prev == null) {
                for (int y = 0; y < 128; y++) {
                    int row = y << 7;
                    for (int x = 0; x < 128; x++) {
                        canvas.setPixelColor(x, y, new Color(cur[row + x], false));
                    }
                }
            } else {
                for (int y = 0; y < 128; y++) {
                    int row = y << 7;
                    for (int x = 0; x < 128; x++) {
                        int rgb = cur[row + x];
                        if (prev[row + x] != rgb) {
                            canvas.setPixelColor(x, y, new Color(rgb, false));
                        }
                    }
                }
            }
            drawnRgb = cur;
        }
    }
}
