package com.aeroportal.command;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;

/**
 * 调试用命令：手工建门/列门/删门。
 *
 * <p>参数解析全部下沉成静态纯函数（{@link #parseCreateCrossDimension}、{@link #matchIdPrefix}、
 * {@link #formatLinkLine}）。这些函数只碰字符串与 {@link ResourceKey}，不依赖 {@link CommandSourceStack}，
 * 才能在纯 JUnit 里覆盖；命令本体只负责把解析结果接到世界和 {@link PortalLinkManager} 上。
 */
public final class AeroPortalsCommand {

    public static final double DEFAULT_WIDTH = 2.0;
    public static final double DEFAULT_HEIGHT = 3.0;

    /** 短码长度：8 位足够区分，又不必让人抄 36 个字符的完整 UUID。 */
    public static final int SHORT_ID_LENGTH = 8;

    /** 接受带连字符或不带连字符的十六进制前缀；长度上限就是 UUID 去掉连字符后的 32 位。 */
    private static final Pattern HEX_PREFIX = Pattern.compile("[0-9a-f]{1,32}");

    public record CreateArgs(BlockPos a, BlockPos b, Direction facing) {
    }

    /** 跨维度建门的解析结果；维度在解析阶段只做语法校验，是否存在要到运行时查注册表。 */
    public record CrossDimCreateArgs(BlockPos a, BlockPos b, Direction facing,
                                     ResourceKey<Level> dimA, ResourceKey<Level> dimB) {
    }

    public enum IdLookupStatus {
        MATCHED,
        NOT_FOUND,
        AMBIGUOUS,
        INVALID
    }

    /** {@code id} 只在 {@link IdLookupStatus#MATCHED} 时非空。 */
    public record IdLookup(IdLookupStatus status, UUID id) {
    }

    private record Corners(BlockPos a, BlockPos b) {
    }

    private AeroPortalsCommand() {
    }

    /** 纯解析，便于单测：六个整数 + 可选朝向（不含维度，保留给只建同维度门的旧调用方）。 */
    public static Optional<CreateArgs> parseCreate(String[] tokens) {
        Optional<Corners> corners = parseCorners(tokens);
        if (corners.isEmpty()) {
            return Optional.empty();
        }
        Direction facing = tokens.length >= 7 ? directionByName(tokens[6]).orElse(Direction.NORTH) : Direction.NORTH;
        return Optional.of(new CreateArgs(corners.get().a(), corners.get().b(), facing));
    }

    /**
     * 跨维度解析：{@code <x1 y1 z1 x2 y2 z2> [facing] [dimA] [dimB]}。
     *
     * <p>第 7 个参数只有在能解析成 {@link Direction} 时才当朝向，否则当 dimA——这样
     * {@code ... minecraft:overworld minecraft:the_nether} 与 {@code ... north minecraft:the_nether}
     * 两种写法都能用。省略的维度回落到 {@code executorDim}（执行者当前维度）。
     *
     * <p>{@code executorDim} 为 null 时直接失败：纯函数拿不到执行者维度，补不全默认值就宁可报错，
     * 不要静默把门建到主世界去。
     */
    public static Optional<CrossDimCreateArgs> parseCreateCrossDimension(String[] tokens, ResourceKey<Level> executorDim) {
        if (executorDim == null) {
            return Optional.empty();
        }
        Optional<Corners> corners = parseCorners(tokens);
        if (corners.isEmpty()) {
            return Optional.empty();
        }

        int index = 6;
        Direction facing = Direction.NORTH;
        if (index < tokens.length) {
            Optional<Direction> explicitFacing = directionByName(tokens[index]);
            if (explicitFacing.isPresent()) {
                facing = explicitFacing.get();
                index++;
            }
        }

        ResourceKey<Level> dimA = executorDim;
        ResourceKey<Level> dimB = executorDim;
        if (index < tokens.length) {
            Optional<ResourceKey<Level>> parsed = parseDimension(tokens[index]);
            if (parsed.isEmpty()) {
                return Optional.empty();
            }
            dimA = parsed.get();
            index++;
        }
        if (index < tokens.length) {
            Optional<ResourceKey<Level>> parsed = parseDimension(tokens[index]);
            if (parsed.isEmpty()) {
                return Optional.empty();
            }
            dimB = parsed.get();
            index++;
        }
        // 多余参数一律拒绝：打错字被静默忽略，比直接报错更难查
        if (index != tokens.length) {
            return Optional.empty();
        }
        return Optional.of(new CrossDimCreateArgs(corners.get().a(), corners.get().b(), facing, dimA, dimB));
    }

    /**
     * 维度 id 的语法解析。只做字符串校验，不查注册表——纯函数里没有 server，
     * 维度是否真的存在由命令在运行时用 {@code MinecraftServer#getLevel} 兜底。
     */
    public static Optional<ResourceKey<Level>> parseDimension(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        try {
            // 非法字符/空路径/大写都会抛 ResourceLocationException（RuntimeException 的子类）
            ResourceLocation id = ResourceLocation.parse(raw);
            return Optional.of(ResourceKey.create(Registries.DIMENSION, id));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private static Optional<Corners> parseCorners(String[] tokens) {
        if (tokens == null || tokens.length < 6) {
            return Optional.empty();
        }
        try {
            BlockPos a = new BlockPos(Integer.parseInt(tokens[0]), Integer.parseInt(tokens[1]),
                    Integer.parseInt(tokens[2]));
            BlockPos b = new BlockPos(Integer.parseInt(tokens[3]), Integer.parseInt(tokens[4]),
                    Integer.parseInt(tokens[5]));
            return Optional.of(new Corners(a, b));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static Optional<Direction> directionByName(String raw) {
        try {
            return Optional.of(Direction.valueOf(raw.toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * 门面必须是竖直的：朝向为上下时 {@code axisW = up × normal} 退化成零向量，
     * 归一化会得到 NaN 并污染存档里的几何。
     */
    public static boolean isUsableFacing(Direction facing) {
        return facing != null && facing.getAxis().isHorizontal();
    }

    /** 短码：UUID 的前 8 位十六进制。 */
    public static String shortId(UUID id) {
        return id.toString().substring(0, SHORT_ID_LENGTH);
    }

    /**
     * 按短码/前缀匹配门 id。
     *
     * <p>用户手上通常只有 list 打出来的 8 位短码，所以必须支持前缀；但前缀可能同时命中多扇门，
     * 这种情况必须报冲突而不是随便挑一扇删掉。
     */
    public static IdLookup matchIdPrefix(String token, Collection<UUID> ids) {
        if (!HEX_PREFIX.matcher(normalizeIdToken(token)).matches()) {
            return new IdLookup(IdLookupStatus.INVALID, null);
        }
        List<UUID> matches = matchingIds(token, ids);
        if (matches.size() == 1) {
            return new IdLookup(IdLookupStatus.MATCHED, matches.get(0));
        }
        return new IdLookup(matches.isEmpty() ? IdLookupStatus.NOT_FOUND : IdLookupStatus.AMBIGUOUS, null);
    }

    /** 所有以该前缀开头的门 id；令牌非法时返回空表（{@link #matchIdPrefix} 负责区分“非法”与“没匹配到”）。 */
    public static List<UUID> matchingIds(String token, Collection<UUID> ids) {
        String prefix = normalizeIdToken(token);
        if (!HEX_PREFIX.matcher(prefix).matches() || ids == null) {
            return List.of();
        }
        return ids.stream()
                .filter(id -> id.toString().replace("-", "").startsWith(prefix))
                .collect(Collectors.toList());
    }

    /** 统一大小写并去掉连字符，让 "1A2B-3C4D" 与 "1a2b3c4d" 等价。 */
    private static String normalizeIdToken(String token) {
        return token == null ? "" : token.trim().toLowerCase(Locale.ROOT).replace("-", "");
    }

    /**
     * 一行一扇门：短码、两侧维度、两侧坐标、门尺寸。
     *
     * <p>尺寸只打印 A 侧：v1 两侧恒等，重复打印只是噪声。
     */
    public static String formatLinkLine(PortalLink link) {
        return shortId(link.id())
                + " " + link.dimA().location()
                + " " + formatPosition(link.a().localOrigin())
                + " -> " + link.dimB().location()
                + " " + formatPosition(link.b().localOrigin())
                + " " + formatSize(link.a());
    }

    private static String formatPosition(Vector3d p) {
        return String.format(Locale.ROOT, "(%.1f, %.1f, %.1f)", p.x, p.y, p.z);
    }

    private static String formatSize(PortalEndpoint endpoint) {
        return String.format(Locale.ROOT, "%.1fx%.1f", endpoint.width(), endpoint.height());
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("aeroportal")
                .requires(source -> source.hasPermission(2))
                .then(Commands.literal("create")
                        .then(Commands.argument("coords", StringArgumentType.greedyString())
                                .executes(AeroPortalsCommand::create)))
                .then(Commands.literal("list").executes(AeroPortalsCommand::list))
                .then(Commands.literal("remove")
                        .then(Commands.argument("id", StringArgumentType.word())
                                .executes(AeroPortalsCommand::remove))));
    }

    private static int create(CommandContext<CommandSourceStack> ctx) {
        String raw = StringArgumentType.getString(ctx, "coords");
        ResourceKey<Level> executorDim = ctx.getSource().getLevel().dimension();
        Optional<CrossDimCreateArgs> parsed =
                parseCreateCrossDimension(raw.trim().split("\\s+"), executorDim);
        if (parsed.isEmpty()) {
            ctx.getSource().sendFailure(Component.literal(
                    "usage: /aeroportal create <x1> <y1> <z1> <x2> <y2> <z2> [facing] [dimA] [dimB]"));
            return 0;
        }
        CrossDimCreateArgs args = parsed.get();
        if (!isUsableFacing(args.facing())) {
            ctx.getSource().sendFailure(Component.literal(
                    "facing must be horizontal (north/south/east/west); up/down cannot span a gate"));
            return 0;
        }
        PortalLinkManager links = AeroPortals.links();
        if (links == null) {
            ctx.getSource().sendFailure(Component.literal("no server"));
            return 0;
        }
        // 解析阶段只校验了字符串，这里必须确认维度真的存在：否则会存下一条永远传送不过去的门
        if (ctx.getSource().getServer().getLevel(args.dimA()) == null) {
            ctx.getSource().sendFailure(Component.literal("unknown dimension: " + args.dimA().location()));
            return 0;
        }
        if (ctx.getSource().getServer().getLevel(args.dimB()) == null) {
            ctx.getSource().sendFailure(Component.literal("unknown dimension: " + args.dimB().location()));
            return 0;
        }

        Vector3d normal = new Vector3d(args.facing().getNormal().getX(),
                args.facing().getNormal().getY(), args.facing().getNormal().getZ());
        Vector3d axisH = new Vector3d(0, 1, 0);
        Vector3d axisW = new Vector3d(axisH).cross(normal).normalize();

        PortalEndpoint a = PortalEndpoint.world(
                new Vector3d(args.a().getX() + 0.5, args.a().getY() + 0.5, args.a().getZ() + 0.5),
                axisW, axisH, DEFAULT_WIDTH, DEFAULT_HEIGHT);
        PortalEndpoint b = PortalEndpoint.world(
                new Vector3d(args.b().getX() + 0.5, args.b().getY() + 0.5, args.b().getZ() + 0.5),
                axisW, axisH, DEFAULT_WIDTH, DEFAULT_HEIGHT);

        PortalLink link = links.create(a, b, args.dimA(), args.dimB());
        ctx.getSource().sendSuccess(() -> Component.literal("created " + formatLinkLine(link)), false);
        return 1;
    }

    private static int list(CommandContext<CommandSourceStack> ctx) {
        PortalLinkManager links = AeroPortals.links();
        if (links == null) {
            return 0;
        }
        Collection<PortalLink> all = links.all();
        if (all.isEmpty()) {
            ctx.getSource().sendSuccess(() -> Component.literal("no portals"), false);
            return 0;
        }
        for (PortalLink link : all) {
            String line = formatLinkLine(link);
            ctx.getSource().sendSuccess(() -> Component.literal(line), false);
        }
        return all.size();
    }

    private static int remove(CommandContext<CommandSourceStack> ctx) {
        PortalLinkManager links = AeroPortals.links();
        if (links == null) {
            return 0;
        }
        String token = StringArgumentType.getString(ctx, "id");
        List<UUID> ids = links.all().stream().map(PortalLink::id).toList();
        IdLookup lookup = matchIdPrefix(token, ids);
        // 用 switch 表达式而不是语句：枚举被全覆盖，语句形式在末尾还会多出一条“不可达 return”
        return switch (lookup.status()) {
            case INVALID -> {
                ctx.getSource().sendFailure(Component.literal(
                        "invalid id: expected 1-32 hex characters, e.g. 1a2b3c4d"));
                yield 0;
            }
            case NOT_FOUND -> {
                ctx.getSource().sendFailure(Component.literal("no portal matches '" + token + "'"));
                yield 0;
            }
            case AMBIGUOUS -> {
                // 冲突时报完整 UUID：候选的 8 位短码此刻必然相同，只列短码等于什么都没说
                List<UUID> candidates = matchingIds(token, ids);
                String shown = candidates.stream().limit(4).map(UUID::toString)
                        .collect(Collectors.joining(", "));
                ctx.getSource().sendFailure(Component.literal("ambiguous id '" + token + "' matches "
                        + candidates.size() + " portals: " + shown + (candidates.size() > 4 ? ", ..." : "")));
                yield 0;
            }
            case MATCHED -> {
                UUID id = lookup.id();
                boolean removed = links.remove(id);
                ctx.getSource().sendSuccess(
                        () -> Component.literal(removed ? "removed " + shortId(id) + " (" + id + ")" : "not found"),
                        false);
                yield removed ? 1 : 0;
            }
        };
    }
}
