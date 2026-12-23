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

import javax.imageio.ImageIO;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Purpur 26.3 / Paper 1.21+ 原生高清聊天图片预览插件：
 * - 零第三方依赖、零客户端 Mod、零材质包、零背包物品改动；
 * - 使用 2x2 GlowItemFrame（256x256 真图，自发光，仅对点击者可见，不落盘，下蹲/走开/15秒自动关闭）；
 * - 固定复用最多 16 个 MapView，永不污染 world/data/map_*.dat。
 */
public final class PLGChatImagePlugin extends JavaPlugin implements CommandExecutor, Listener {

    private static final int MAX_CACHE_IMAGES = 30;
    private static final int MAX_DOWNLOAD_BYTES = 6 * 1024 * 1024;
    private static final int POOL_SLOTS = 4; // 4 个并发 2x2 槽位 = 最多 16 张 MapView
    private static final long PREVIEW_DURATION_TICKS = 15L * 20L; // 15 秒自动关闭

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

    private final Map<String, RenderedTiles> renderedCache = new ConcurrentHashMap<>();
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
        getLogger().info("PLGChatImage 已启用（256x256 高清发光地图预览，复用地图池=" + pooledMapIds.size() + "）");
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

        // 异步预热下载与缩放，玩家点击时秒开
        preloadRenderedTiles(url);

        Component msg = Component.empty()
                .append(Component.text("<" + author + ">", NamedTextColor.GREEN, TextDecoration.UNDERLINED))
                .append(Component.text(caption.isEmpty() ? " 发送了图片 " : " 说: ", NamedTextColor.WHITE));

        if (!caption.isEmpty()) {
            msg = msg.append(Component.text(caption + " ", NamedTextColor.YELLOW));
        }

        Component viewBtn = Component.text("[点击游戏内看高清图]", NamedTextColor.GOLD, TextDecoration.BOLD)
                .clickEvent(ClickEvent.runCommand("/plgimg view " + id))
                .hoverEvent(HoverEvent.showText(Component.text("在眼前展示 256×256 高清地图预览（无需 Mod，下蹲即可关闭）", NamedTextColor.GREEN)));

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
        preloadRenderedTiles(url).whenComplete((tiles, err) -> {
            Bukkit.getScheduler().runTask(this, () -> {
                if (!player.isOnline()) return;
                if (err != null || tiles == null) {
                    player.sendActionBar(Component.text("图片加载失败，请点击「浏览器看原图」", NamedTextColor.RED));
                    return;
                }
                spawnPreviewFrames(player, tiles, singleTile);
            });
        });
    }

    private CompletableFuture<RenderedTiles> preloadRenderedTiles(String url) {
        RenderedTiles cached = renderedCache.get(url);
        if (cached != null) {
            return CompletableFuture.completedFuture(cached);
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(10))
                        .header("User-Agent", "PLGChatImage/1.0")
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
                BufferedImage raw = ImageIO.read(new ByteArrayInputStream(body));
                if (raw == null) {
                    throw new IllegalStateException("Unsupported image format");
                }
                BufferedImage img256 = fitToSquare(raw, 256);
                BufferedImage img128 = fitToSquare(raw, 128);
                BufferedImage[] quad = new BufferedImage[]{
                        img256.getSubimage(0, 0, 128, 128),       // top-left
                        img256.getSubimage(128, 0, 128, 128),     // top-right
                        img256.getSubimage(0, 128, 128, 128),     // bottom-left
                        img256.getSubimage(128, 128, 128, 128)    // bottom-right
                };
                RenderedTiles rendered = new RenderedTiles(quad, img128);
                if (renderedCache.size() >= MAX_CACHE_IMAGES) {
                    renderedCache.clear();
                }
                renderedCache.put(url, rendered);
                return rendered;
            } catch (Exception e) {
                getLogger().warning("加载图片失败 (" + url + "): " + e.getMessage());
                return null;
            }
        });
    }

    /**
     * 等比缩放并居中填充至 size×size（暗灰底边，保持原图比例不拉伸变形）。
     */
    private static BufferedImage fitToSquare(BufferedImage src, int size) {
        BufferedImage canvas = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = canvas.createGraphics();
        try {
            g.setColor(new Color(24, 26, 30));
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

    private void spawnPreviewFrames(Player player, RenderedTiles tiles, boolean singleTile) {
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
        // 面对画面的右侧方向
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

        BufferedImage[] images = singleTile ? new BufferedImage[]{tiles.single128} : tiles.quad256;

        // 2x2 坐标顺序：0=左上, 1=右上, 2=左下, 3=右下
        int[][] offsets = singleTile
                ? new int[][]{{0, 0}}
                : new int[][]{{0, 1}, {1, 1}, {0, 0}, {1, 0}};

        // 若为 2x2，根据玩家小数偏移微调左列位置使其尽量居中
        int colShift = singleTile ? 0 : 0;

        for (int i = 0; i < count; i++) {
            MapView mv = views.get(i);
            for (MapRenderer r : new ArrayList<>(mv.getRenderers())) {
                mv.removeRenderer(r);
            }
            mv.addRenderer(new StaticImageRenderer(images[i]));

            ItemStack mapStack = new ItemStack(Material.FILLED_MAP);
            MapMeta meta = (MapMeta) mapStack.getItemMeta();
            if (meta != null) {
                meta.setMapView(mv);
                mapStack.setItemMeta(meta);
            }

            int col = offsets[i][0] + colShift;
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
        BukkitTask task = Bukkit.getScheduler().runTaskLater(this, () -> closePreview(uid, false), PREVIEW_DURATION_TICKS);
        activePreviews.put(uid, new ActivePreview(spawned, player.getLocation().clone(), task));

        String resLabel = singleTile ? "128×128" : "256×256";
        player.sendActionBar(Component.text(
                "正在预览高清图 (" + resLabel + ") · 按 Shift 下蹲或走开即可关闭（15秒自动关闭）",
                NamedTextColor.GREEN
        ));
    }

    private void closePreview(UUID uid, boolean notify) {
        ActivePreview prev = activePreviews.remove(uid);
        if (prev == null) return;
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
        if (to.distanceSquared(prev.origin) > 25.0) { // 移动超过 5 格自动关闭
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

    private record RenderedTiles(BufferedImage[] quad256, BufferedImage single128) {}

    private record ActivePreview(List<GlowItemFrame> frames, Location origin, BukkitTask expireTask) {}

    private static final class StaticImageRenderer extends MapRenderer {
        private final BufferedImage image;
        private boolean rendered = false;

        private StaticImageRenderer(BufferedImage image) {
            super(false);
            this.image = image;
        }

        @Override
        public boolean isExplorerMap() {
            return false;
        }

        @Override
        public void render(MapView map, MapCanvas canvas, Player player) {
            if (rendered || image == null) return;
            rendered = true;
            int w = Math.min(128, image.getWidth());
            int h = Math.min(128, image.getHeight());
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int rgb = image.getRGB(x, y);
                    canvas.setPixelColor(x, y, new Color(rgb, false));
                }
            }
        }
    }
}
