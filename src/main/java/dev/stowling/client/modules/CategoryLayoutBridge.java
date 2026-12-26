package dev.stowling.client.modules;

import com.stowling.modules.category.BlockBox;
import com.stowling.modules.category.CategoryLayoutRequest;
import com.stowling.modules.category.CategoryLayoutResult;
import com.stowling.modules.category.CategoryLayoutTemplate;
import com.stowling.modules.category.CategoryLayoutTemplate.DeclaredFacility;
import com.stowling.modules.category.CategoryLayoutTemplate.SliceStatus;
import com.stowling.modules.category.CategoryLayoutTemplate.StandingPlan;
import com.stowling.modules.category.CategoryLayoutTemplate.TemplateGroup;
import com.stowling.modules.category.CategoryLayoutTemplate.UnassignedStanding;
import com.stowling.modules.category.CategoryWorldObservation.BlockKind;
import com.stowling.modules.category.CategoryWorldObservation.ObservedBlock;
import com.stowling.modules.category.RecognitionMode;
import com.stowling.modules.category.ScanOperation;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.CategoryRuleRegistry;
import dev.stowling.v2.control.CategoryScanRequest;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryItemBinding;
import dev.stowling.v2.model.CategoryPositionDraft;
import dev.stowling.v2.model.CategoryStandingPlan;
import dev.stowling.v2.model.CategoryStandingPoint;
import dev.stowling.v2.model.CategoryZoneOptions;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.model.SupportBlockAssignment;
import dev.stowling.v2.scan.CategoryScanBlock;
import dev.stowling.v2.scan.CategoryScanDefinition;
import dev.stowling.v2.scan.CategoryScanResult;
import dev.stowling.v2.scan.CategoryScanSlice;
import dev.stowling.v2.scan.SavedCategoryLayout;
import dev.stowling.v2.scan.SupportBlockSelection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;

/** Thin parameter and result adapter for the shared category module. */
public final class CategoryLayoutBridge {
    private CategoryLayoutBridge() {
    }

    public static CategoryLayoutRequest toModuleRequest(CategoryScanRequest request) {
        Objects.requireNonNull(request, "request");
        AreaBounds area = Objects.requireNonNull(request.area(), "area");
        ScanOperation operation = operation(request);
        CategoryScanDefinition source = request.scan() != null
                ? request.scan() : request.previousScan();
        CategoryZoneOptions options = request.categoryOptions();
        String explicitMode = options == null ? null : options.recognitionMode();
        RecognitionMode recognition = recognitionMode(request, source, options, operation);
        CategoryLayoutTemplate existing = source == null ? null
                : toModuleTemplate(source, explicitMode);
        boolean autoStanding = request.autoStandingEnabled() != null
                ? request.autoStandingEnabled()
                : source != null && source.autoStandingEnabled();
        boolean boxPlacement = request.boxPlacementEnabled() != null
                ? request.boxPlacementEnabled()
                : source != null && source.boxPlacementEnabled();
        Set<Identifier> ignored = identifiers(options == null
                ? List.of() : options.ignoredBlockIds());
        Map<Identifier, BlockPos> assignments = new HashMap<>();
        for (SupportBlockAssignment assignment : request.supportBlockAssignments()) {
            assignments.put(Identifier.parse(assignment.itemId()),
                    toBlockPos(assignment.position()));
        }
        Set<BlockPos> excluded = new HashSet<>();
        if (options != null) {
            excluded.addAll(options.excludedMarkerPositions().stream()
                    .map(CategoryLayoutBridge::toBlockPos).toList());
        }
        List<CategoryLayoutRequest.ExtraItemRule> extraRules = options == null
                ? List.of() : extraRules(options.multiItemBindings());
        Set<Identifier> extraSupport = identifiers(request.supportBlockIds());
        return new CategoryLayoutRequest(toBlockPos(area, true), toBlockPos(area, false), operation,
                recognition, autoStanding, boxPlacement, existing,
                options != null && options.ignoreSupportBlock(), ignored, assignments, excluded,
                options != null && options.ignoreRepeatedBlocks(), extraRules, extraSupport);
    }

    public static CategoryScanResult toPanelResult(CategoryScanRequest request,
            CategoryLayoutResult result, UUID diagnosticId) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(result, "result");
        CategoryScanDefinition prior = request.scan() != null
                ? request.scan() : request.previousScan();
        CategoryLayoutTemplate template = result.template();
        List<CategoryBindingDefinition> panelTemplates = panelTemplates(request, prior, template);
        CategoryScanDefinition scan = toPanelScan(request, prior, template, panelTemplates);
        List<CategoryBindingDefinition> bindings;
        if (scan.slices().size() == scan.sliceCount()) {
            if (request.scan() != null) {
                bindings = SavedCategoryLayout.savedBindings(scan);
            } else {
                try {
                    bindings = SavedCategoryLayout.savedBindings(scan);
                } catch (IllegalArgumentException ignored) {
                    bindings = result.bindings().stream()
                            .map(binding -> panelBinding(binding, template, panelTemplates, prior))
                            .toList();
                }
            }
        } else {
            bindings = result.bindings().stream()
                    .map(binding -> panelBinding(binding, template, panelTemplates, prior))
                    .toList();
        }
        CategoryScanResult.RefreshSummary refresh = result.refreshSummary() == null ? null
                : new CategoryScanResult.RefreshSummary(validSlices(template.slices()),
                        template.sliceCount(), result.refreshSummary().added(),
                        result.refreshSummary().removed(), result.refreshSummary().changed());
        CategoryScanResult.StationPreservation stations = result.stationPreservation() == null
                ? null : new CategoryScanResult.StationPreservation(
                        result.stationPreservation().preserved(),
                        result.stationPreservation().migrated(),
                        result.stationPreservation().unassigned(), null);
        return new CategoryScanResult(scan, bindings, diagnosticId,
                result.detectedSupportBlockIds().stream()
                        .map(Identifier::toString).toList(), refresh,
                stations, supportSelection(request, result), result.boxPlacementWarning());
    }

    private static ScanOperation operation(CategoryScanRequest request) {
        if (request.supportSelectionOnly()) {
            return ScanOperation.SUPPORT_QUERY;
        }
        if (Boolean.TRUE.equals(request.refreshMarkers())) {
            return ScanOperation.REFRESH_MARKERS;
        }
        if (request.scan() != null) {
            return ScanOperation.VERIFY;
        }
        return ScanOperation.PREVIEW;
    }

    private static RecognitionMode recognitionMode(CategoryScanRequest request,
            CategoryScanDefinition source, CategoryZoneOptions options, ScanOperation operation) {
        String explicit = options == null ? null : options.recognitionMode();
        if ("container-item".equals(explicit)) {
            return RecognitionMode.CONTAINER_CONTENTS;
        }
        if ("marker".equals(explicit)) {
            return RecognitionMode.MARKER;
        }
        if ("unstackable".equals(explicit)) {
            return RecognitionMode.UNSTACKABLE;
        }
        if (operation == ScanOperation.PREVIEW) {
            return RecognitionMode.AUTO;
        }
        if (source != null && source.templates().stream().allMatch(group ->
                CategoryRuleRegistry.CONTAINER_CONTENTS.equals(group.ruleId()))) {
            return RecognitionMode.CONTAINER_CONTENTS;
        }
        return RecognitionMode.MARKER;
    }

    private static CategoryLayoutTemplate toModuleTemplate(
            CategoryScanDefinition scan, String explicitMode) {
        List<TemplateGroup> groups = scan.templates().stream()
                .map(binding -> toGroup(binding, explicitMode)).toList();
        List<ObservedBlock> blocks = scan.blocks().stream()
                .map(CategoryLayoutBridge::toObservedBlock).toList();
        List<SliceStatus> slices = scan.slices().stream()
                .map(slice -> new SliceStatus(slice.index(),
                toBlockPos(slice.origin()), slice.reason().isEmpty() ? null : slice.reason(),
                Set.copyOf(slice.skippedTemplateIds()))).toList();
        Map<UUID, List<BlockPos>> anchors = new HashMap<>();
        scan.markerAnchors().forEach((id, values) -> anchors.put(id,
                values.stream().map(CategoryLayoutBridge::toBlockPos).toList()));
        Map<UUID, BlockPos> slots = new HashMap<>();
        scan.attachmentSlots().forEach((id, value) -> slots.put(id, toBlockPos(value)));
        List<UnassignedStanding> unassigned = scan.unassignedStations().stream()
                .map(value -> new UnassignedStanding(null,
                        toBlockPos(value.position()), value.standingId()))
                .toList();
        List<DeclaredFacility> facilities = scan.facilities().stream()
                .flatMap(value -> value.blockIds().stream().map(id -> new DeclaredFacility(
                        toBlockPos(value.position()), Identifier.parse(id))))
                .toList();
        RecognitionMode mode = groups.stream().allMatch(group ->
                CategoryRuleRegistry.CONTAINER_CONTENTS.equals(group.ruleId()))
                ? RecognitionMode.CONTAINER_CONTENTS : RecognitionMode.MARKER;
        return new CategoryLayoutTemplate(toBlockPos(scan.area(), true),
                toBlockPos(scan.area(), false),
                Identifier.parse(scan.dimension()), scan.axis(), scan.step(), scan.templateIndex(),
                scan.sliceCount(), mode, groups, blocks, slices, anchors, slots,
                unassigned, facilities,
                scan.autoStandingEnabled(), scan.playerReach() == null ? 4.5 : scan.playerReach(),
                scan.boxPlacementEnabled(), scan.boxPlacementPosition() == null
                        ? null : toBlockPos(scan.boxPlacementPosition()));
    }

    private static TemplateGroup toGroup(CategoryBindingDefinition binding, String explicitMode) {
        CategoryStandingPlan plan = binding.standingPlan();
        BlockPos standing = null;
        if (plan.enabled() && !plan.points().isEmpty()) {
            standing = toBlockPos(plan.points().getFirst().position().blockPosition());
        }
        StandingPlan modulePlan = new StandingPlan(plan.enabled(), standing);
        Boolean ignoreSupport = binding.optionsEnabled() && binding.categoryOptions() != null
                ? binding.categoryOptions().ignoreSupportBlock() : null;
        Boolean ignoreRepeated = binding.optionsEnabled() && binding.categoryOptions() != null
                ? binding.categoryOptions().ignoreRepeatedBlocks() : null;
        String ruleId = resolveGroupRuleId(binding, explicitMode);
        return new TemplateGroup(binding.id(), binding.name(), toBlockBox(binding.markerArea()),
                toBlockBox(binding.storageArea()), ruleId, modulePlan,
                ignoreSupport, ignoreRepeated, extraRules(binding.categoryOptions()));
    }

    private static String resolveGroupRuleId(
            CategoryBindingDefinition binding, String explicitMode) {
        if (binding.optionsEnabled() && binding.categoryOptions() != null) {
            String local = binding.categoryOptions().recognitionMode();
            if ("container-item".equals(local)) {
                return CategoryRuleRegistry.CONTAINER_CONTENTS;
            }
            if ("marker".equals(local)) {
                return "DIRECT_BLOCK_ID";
            }
            return binding.ruleId();
        }
        if ("container-item".equals(explicitMode)) {
            return CategoryRuleRegistry.CONTAINER_CONTENTS;
        }
        if ("marker".equals(explicitMode)) {
            return "DIRECT_BLOCK_ID";
        }
        return binding.ruleId();
    }

    private static ObservedBlock toObservedBlock(CategoryScanBlock block) {
        BlockKind kind = switch (block.kind()) {
            case "chest" -> BlockKind.CHEST;
            case "single" -> BlockKind.SINGLE;
            case "barrel" -> BlockKind.BARREL;
            case "slab" -> BlockKind.SLAB;
            case "stairs" -> BlockKind.STAIRS;
            case "checker" -> BlockKind.CHECKER;
            case "glass" -> BlockKind.GLASS;
            default -> block.kind().equals("quartz") ? BlockKind.QUARTZ : BlockKind.DIRECT;
        };
        Direction facing = switch (block.facing()) {
            case "south" -> Direction.SOUTH;
            case "east" -> Direction.EAST;
            case "west" -> Direction.WEST;
            case "up" -> Direction.UP;
            case "down" -> Direction.DOWN;
            default -> Direction.NORTH;
        };
        return new ObservedBlock(toBlockPos(block.position()),
                Identifier.parse(block.blockId()), kind,
                facing, block.partner() == null ? null : toBlockPos(block.partner()), block.turns(),
                block.upper(), block.displaySupport() != null, kind == BlockKind.QUARTZ,
                kind != BlockKind.DIRECT, false, false);
    }

    private static List<CategoryBindingDefinition> panelTemplates(CategoryScanRequest request,
            CategoryScanDefinition prior, CategoryLayoutTemplate template) {
        Map<UUID, CategoryBindingDefinition> old = new HashMap<>();
        if (prior != null) {
            prior.templates().forEach(binding -> old.put(binding.id(), binding));
        }
        return template.groups().stream().map(group -> {
            String ruleId = panelRuleId(group.ruleId(), template.resolvedRecognitionMode());
            CategoryBindingDefinition value = old.get(group.id());
            if (value == null) {
                return new CategoryBindingDefinition(group.id(),
                        toArea(group.markerArea()),
                        toArea(group.storageArea()), ruleId, List.of(), List.of(), null,
                        StoragePolicy.DEFAULT, false, group.name(), false,
                        request.categoryOptions(), panelStanding(group.standingPlan()));
            }
            CategoryStandingPlan standing = value.standingPlan();
            if (template.autoStandingEnabled() && group.standingPlan().enabled()
                    && (prior == null || !prior.autoStandingEnabled() || !standing.enabled())) {
                standing = panelStanding(group.standingPlan());
            }
            if (ruleId.equals(value.ruleId()) && standing.equals(value.standingPlan())) {
                return value;
            }
            return withRuleAndStanding(value, ruleId, standing);
        }).toList();
    }

    private static CategoryScanDefinition toPanelScan(CategoryScanRequest request,
            CategoryScanDefinition prior, CategoryLayoutTemplate template,
            List<CategoryBindingDefinition> panelTemplates) {
        Map<BlockPos, BlockPosition> priorSupports = new HashMap<>();
        if (prior != null) {
            prior.blocks().forEach(value -> {
                if (value.displaySupport() != null) {
                    priorSupports.put(toBlockPos(value.position()), value.displaySupport());
                }
            });
        }
        List<CategoryScanBlock> blocks = template.blocks().stream()
                .map(value -> toPanelBlock(value, priorSupports)).toList();
        int totalGroups = panelTemplates.size();
        List<CategoryScanSlice> slices = template.slices().stream()
                .map(slice -> {
                    String reason = slice.reason() == null ? "" : slice.reason();
                    List<UUID> skipped = slice.skippedGroupIds().stream().toList();
                    if (!reason.isEmpty()) {
                        skipped = List.of();
                    } else if (totalGroups > 0 && skipped.size() >= totalGroups) {
                        reason = "全部展示位为空，已跳过";
                        skipped = List.of();
                    }
                    return new CategoryScanSlice(slice.index(), toPosition(slice.origin()),
                            reason, skipped);
                }).toList();
        Map<UUID, List<BlockPosition>> anchors = new HashMap<>();
        template.markerAnchors().forEach((id, values) -> anchors.put(id,
                values.stream().map(CategoryLayoutBridge::toPosition).toList()));
        Map<UUID, BlockPosition> slots = new HashMap<>();
        template.attachmentSlots().forEach((id, value) -> slots.put(id, toPosition(value)));
        List<CategoryScanDefinition.UnassignedStation> unassigned =
                template.unassignedStandings().stream()
                .filter(value -> value.standingBlock() != null)
                .map(value -> new CategoryScanDefinition.UnassignedStation(value.reason(),
                        toPosition(value.standingBlock()))).toList();
        Map<BlockPosition, List<String>> facilityIds = new LinkedHashMap<>();
        template.facilities().forEach(value -> facilityIds.computeIfAbsent(
                toPosition(value.pos()), ignored -> new ArrayList<>())
                .add(value.blockId().toString()));
        List<CategoryScanDefinition.Facility> facilities = facilityIds.entrySet().stream()
                .map(value -> new CategoryScanDefinition.Facility(value.getKey(),
                        value.getValue().stream().distinct().toList(), true))
                .toList();
        AreaBounds area = new AreaBounds(template.minBlock().getX(), template.minBlock().getY(),
                template.minBlock().getZ(), template.maxBlock().getX(), template.maxBlock().getY(),
                template.maxBlock().getZ());
        return new CategoryScanDefinition(area, template.dimension().toString(), template.axis(),
                template.step(), template.templateIndex(), template.sliceCount(),
                panelTemplates, blocks,
                slices, prior == null ? null : prior.canvasSize(), anchors, slots,
                unassigned, facilities,
                prior == null ? CategoryScanDefinition.MANUAL : prior.markerRefreshMode(),
                template.autoStandingEnabled(), template.playerReach(),
                template.boxPlacementEnabled(),
                template.boxPlacementPosition() == null ? null
                        : toPosition(template.boxPlacementPosition()));
    }

    private static CategoryBindingDefinition panelBinding(
            CategoryLayoutResult.ResolvedBinding binding,
            CategoryLayoutTemplate template, List<CategoryBindingDefinition> panelTemplates,
            CategoryScanDefinition prior) {
        CategoryBindingDefinition base = panelTemplates.stream()
                .filter(value -> value.id().equals(binding.templateGroupId())).findFirst()
                .orElseThrow();
        CategoryLayoutTemplate.TemplateGroup group = template.groups().stream()
                .filter(value -> value.id().equals(binding.templateGroupId()))
                .findFirst().orElseThrow();
        CategoryStandingPlan standing = group.standingPlan().enabled()
                && group.standingPlan().standingBlock() != null
                ? new CategoryStandingPlan(true, List.of(new CategoryStandingPoint(
                        CategoryPositionDraft.of(
                                toPosition(group.standingPlan().standingBlock())), null,
                        null, false, false))) : new CategoryStandingPlan(false, List.of());
        if (binding.standingBlock() != null) {
            standing = new CategoryStandingPlan(true, List.of(new CategoryStandingPoint(
                    CategoryPositionDraft.of(toPosition(binding.standingBlock())), null, null,
                    false, false)));
        }
        StoragePolicy policy = base.storagePolicy();
        if (binding.boxPosition() != null) {
            BlockPosition box = toPosition(binding.boxPosition());
            policy = new StoragePolicy(policy.mode(), policy.loosePercent(),
                    policy.allowPartialBoxes(),
                    new AreaBounds(box.x(), box.y(), box.z(), box.x(), box.y(), box.z()),
                    policy.refillLoose(), policy.looseSlots(), policy.partialBoxDestinationRef(),
                    policy.refillLooseFullBoxes(), policy.arrangement());
        }
        String rule = binding.ruleId();
        if (template.resolvedRecognitionMode() == RecognitionMode.CONTAINER_CONTENTS) {
            rule = CategoryRuleRegistry.CONTAINER_CONTENTS;
        }
        return new CategoryBindingDefinition(base.id(), toArea(binding.markerArea()),
                toArea(binding.storageArea()), rule, base.ignoredMarkerBlockIds(),
                base.containerOverrides(), base.standingArea(), policy, base.wholeStorage(),
                base.name(),
                base.optionsEnabled(), base.categoryOptions(), standing);
    }

    private static SupportBlockSelection supportSelection(CategoryScanRequest request,
            CategoryLayoutResult result) {
        if (result.supportSelection() == null) {
            return null;
        }
        String dimension = request.area() == null ? "" : request.scan() != null
                ? request.scan().dimension()
                : request.previousScan() == null ? "" : request.previousScan().dimension();
        List<SupportBlockSelection.Item> items = new ArrayList<>();
        result.supportSelection().selections().forEach((id, selection) -> {
            List<SupportBlockSelection.Candidate> candidates = selection.candidates().stream()
                    .map(position -> supportCandidate(position, selection, result))
                    .toList();
            boolean ignored = request.categoryOptions() != null
                    && request.categoryOptions().ignoreSupportBlock()
                    && request.categoryOptions().ignoredBlockIds().contains(id.toString());
            items.add(new SupportBlockSelection.Item(id.toString(), ignored, dimension,
                    selection.selectedPosition() == null ? null
                            : toPosition(selection.selectedPosition()),
                    candidates, selection.conflict(), selection.conflict(), selection.invalid()));
        });
        return new SupportBlockSelection(true, dimension, null, items);
    }

    private static SupportBlockSelection.Candidate supportCandidate(BlockPos position,
            CategoryLayoutResult.SupportSelection selection, CategoryLayoutResult result) {
        CategoryLayoutResult.ResolvedBinding match = result.bindings().stream()
                .filter(binding -> binding.markerArea().contains(position)
                        || binding.storageArea().contains(position))
                .findFirst().orElse(null);
        int slice = match == null ? -1 : match.sliceIndex();
        List<BlockPosition> storage = result.bindings().stream()
                .filter(binding -> binding.sliceIndex() == slice)
                .map(binding -> toPosition(binding.storageArea().minBlock())).toList();
        List<String> items = match == null ? List.of()
                : match.resolvedItems().stream().map(Identifier::toString).toList();
        return new SupportBlockSelection.Candidate(toPosition(position), slice,
                slice < 0 ? "" : Integer.toString(slice), storage, items,
                selection.conflict() == null, selection.conflict());
    }

    private static List<CategoryLayoutRequest.ExtraItemRule> extraRules(
            CategoryZoneOptions options) {
        return options == null ? List.of() : extraRules(options.multiItemBindings());
    }

    private static List<CategoryLayoutRequest.ExtraItemRule> extraRules(
            List<CategoryItemBinding> values) {
        if (values == null) {
            return List.of();
        }
        return values.stream().map(value -> new CategoryLayoutRequest.ExtraItemRule(
                value.targetType().equals("marker-id") && !value.markerId().isBlank()
                        ? Identifier.parse(value.markerId()) : null,
                value.targetType().equals("marker-position") && value.position() != null
                        ? toBlockPos(value.position().blockPosition()) : null,
                value.targetType().equals("container") && value.position() != null
                        ? toBlockPos(value.position().blockPosition()) : null,
                identifiers(value.itemIdList()))).toList();
    }

    private static Set<Identifier> identifiers(List<String> values) {
        return values == null ? Set.of() : values.stream()
                .map(Identifier::parse).collect(java.util.stream.Collectors.toSet());
    }

    private static CategoryStandingPlan panelStanding(StandingPlan plan) {
        if (!plan.enabled()) {
            return new CategoryStandingPlan(false, List.of());
        }
        return new CategoryStandingPlan(true, List.of(new CategoryStandingPoint(
                CategoryPositionDraft.of(toPosition(plan.standingBlock())), null, null,
                false, false)));
    }

    private static String panelRuleId(String ruleId, RecognitionMode resolvedMode) {
        if (resolvedMode == RecognitionMode.CONTAINER_CONTENTS
                || CategoryRuleRegistry.CONTAINER_CONTENTS.equals(ruleId)) {
            return CategoryRuleRegistry.CONTAINER_CONTENTS;
        }
        if (resolvedMode == RecognitionMode.UNSTACKABLE
                || CategoryRuleRegistry.UNSTACKABLE.equals(ruleId)) {
            return CategoryRuleRegistry.UNSTACKABLE;
        }
        return "DIRECT_BLOCK_ID";
    }

    private static CategoryBindingDefinition withRuleAndStanding(
            CategoryBindingDefinition value, String ruleId, CategoryStandingPlan standing) {
        return new CategoryBindingDefinition(value.id(), value.markerArea(), value.storageArea(),
                ruleId, value.ignoredMarkerBlockIds(), value.containerOverrides(),
                value.standingArea(), value.storagePolicy(), value.wholeStorage(), value.name(),
                value.optionsEnabled(), value.categoryOptions(), standing);
    }

    private static int validSlices(List<SliceStatus> slices) {
        return (int) slices.stream().filter(SliceStatus::valid).count();
    }

    private static CategoryScanBlock toPanelBlock(ObservedBlock block,
            Map<BlockPos, BlockPosition> priorSupports) {
        String kind = block.kind().name().toLowerCase();
        String facing = block.facing() == null ? "north" : block.facing().getName();
        return new CategoryScanBlock(toPosition(block.pos()), block.blockId().toString(), kind,
                facing, block.partner() == null ? null : toPosition(block.partner()), block.turns(),
                block.upper(), priorSupports.get(block.pos()));
    }

    private static BlockBox toBlockBox(AreaBounds area) {
        return new BlockBox(toBlockPos(area, true), toBlockPos(area, false));
    }

    private static AreaBounds toArea(com.stowling.modules.category.BlockBox area) {
        return new AreaBounds(area.minBlock().getX(), area.minBlock().getY(),
                area.minBlock().getZ(),
                area.maxBlock().getX(), area.maxBlock().getY(), area.maxBlock().getZ());
    }

    private static BlockPos toBlockPos(AreaBounds area, boolean min) {
        return new BlockPos(min ? area.minX() : area.maxX(), min ? area.minY() : area.maxY(),
                min ? area.minZ() : area.maxZ());
    }

    private static BlockPos toBlockPos(BlockPosition position) {
        return new BlockPos(position.x(), position.y(), position.z());
    }

    private static BlockPosition toPosition(BlockPos position) {
        return new BlockPosition(position.getX(), position.getY(), position.getZ());
    }
}


