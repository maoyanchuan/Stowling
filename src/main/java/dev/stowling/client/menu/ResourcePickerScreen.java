package dev.stowling.client.menu;

import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractScrollArea;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class ResourcePickerScreen extends MenuScreen {
    private static final int LIST_Y = SUB_CONTENT_Y + ROW + 6;
    private final List<Option> options;
    private final boolean multi;
    private final boolean allowClear;
    private final Set<String> selected;
    private final Consumer<List<String>> onConfirm;
    private String query = "";
    private AbstractScrollArea list;
    private Component notice;

    enum Kind {
        COORDINATE, REGION, CATEGORY_ZONE, FOLDER, WAREHOUSE
    }

    private record Option(String ref, String title, String detail) {
        boolean matches(String q) {
            if (q == null || q.isBlank()) {
                return true;
            }
            String lower = q.strip().toLowerCase(Locale.ROOT);
            return (title + " " + detail).toLowerCase(Locale.ROOT).contains(lower);
        }
    }

    static ResourcePickerScreen single(Screen parent, Component title,
            CoordinateDirectory directory, EnumSet<Kind> kinds, String current,
            boolean allowClear, Consumer<String> onPick) {
        List<String> init = current == null || current.isBlank() ? List.of() : List.of(current);
        return new ResourcePickerScreen(parent, title, buildOptions(directory, kinds),
                false, allowClear, init,
                values -> onPick.accept(values.isEmpty() ? "" : values.getFirst()));
    }

    static ResourcePickerScreen multi(Screen parent, Component title,
            CoordinateDirectory directory, EnumSet<Kind> kinds, List<String> current,
            Consumer<List<String>> onPick) {
        return new ResourcePickerScreen(parent, title, buildOptions(directory, kinds),
                true, true, current == null ? List.of() : current, onPick);
    }

    private ResourcePickerScreen(Screen parent, Component title, List<Option> options,
            boolean multi, boolean allowClear, List<String> initial,
            Consumer<List<String>> onConfirm) {
        super(parent, title);
        this.options = options;
        this.multi = multi;
        this.allowClear = allowClear;
        this.selected = new LinkedHashSet<>(initial);
        this.onConfirm = onConfirm;
    }

    @Override
    protected void init() {
        int left = panelLeft();
        int totalWidth = panelWidth();
        addInput(label("loc_search"), left, SUB_CONTENT_Y, totalWidth, query, v -> {
            query = v;
            showOptions();
        });
        int fx = left;
        if (multi) {
            addButton(label("confirm"), fx, footerY(), 76, () -> {
                onConfirm.accept(List.copyOf(selected));
                onClose();
            });
            fx += 80;
        }
        if (allowClear) {
            addButton(label("clear_selection"), fx, footerY(), 76, () -> {
                selected.clear();
                if (!multi) {
                    onConfirm.accept(List.of());
                    onClose();
                } else {
                    showOptions();
                }
            });
            fx += 80;
        }
        addButton(Component.translatable("gui.cancel"), fx, footerY(), 76, this::onClose);
        showOptions();
    }

    private void showOptions() {
        if (list != null) {
            removeWidget(list);
            list = null;
        }
        int rowWidth = panelWidth() - 12;
        var contents = LinearLayout.vertical().spacing(3);
        int count = 0;
        for (var opt : options) {
            if (!opt.matches(query)) {
                continue;
            }
            count++;
            var line = contents.addChild(LinearLayout.horizontal().spacing(4));
            boolean checked = selected.contains(opt.ref());
            String btnLabel = multi ? (checked ? "[已选]" : "[选择]")
                    : (checked ? "当前" : "选择");
            line.addChild(button(Component.literal(btnLabel), 52, () -> {
                if (multi) {
                    if (selected.contains(opt.ref())) {
                        selected.remove(opt.ref());
                    } else {
                        selected.add(opt.ref());
                    }
                    showOptions();
                } else {
                    onConfirm.accept(List.of(opt.ref()));
                    onClose();
                }
            }));
            String text = opt.detail().isBlank()
                    ? opt.title() : opt.title() + "  " + opt.detail();
            line.addChild(new MultiLineTextWidget(Component.literal(text), font)
                    .setMaxWidth(Math.max(80, rowWidth - 60)));
        }
        if (count == 0) {
            notice = label("empty");
        } else {
            notice = null;
            var layout = addList(contents, panelLeft(), LIST_Y, footerY() - LIST_Y - 8);
            layout.visitWidgets(widget -> list = (AbstractScrollArea) widget);
        }
    }

    private static List<Option> buildOptions(CoordinateDirectory dir, EnumSet<Kind> kinds) {
        if (dir == null) {
            return List.of();
        }
        List<Option> result = new ArrayList<>();
        if (kinds.contains(Kind.COORDINATE)) {
            for (var p : dir.coordinates()) {
                result.add(new Option("coordinate:" + p.id(), "[点] " + p.name(),
                        LocationMenuData.formatPoint(p)));
            }
        }
        if (kinds.contains(Kind.REGION)) {
            for (var r : dir.regions()) {
                result.add(new Option("region:" + r.id(), "[区] " + r.name(),
                        LocationMenuData.formatBounds(r.firstX(), r.firstY(), r.firstZ(),
                                r.secondX(), r.secondY(), r.secondZ())));
            }
        }
        if (kinds.contains(Kind.CATEGORY_ZONE)) {
            for (var z : dir.categoryZones()) {
                result.add(new Option("category-zone:" + z.id(), "[分类] " + z.name(),
                        LocationMenuData.formatCategoryZone(z)));
            }
        }
        if (kinds.contains(Kind.FOLDER)) {
            for (var f : LocationMenuData.folders(dir)) {
                result.add(new Option("folder:" + f.id(), "[文件夹] " + f.name(), ""));
            }
        }
        if (kinds.contains(Kind.WAREHOUSE)) {
            for (var w : LocationMenuData.warehouses(dir)) {
                result.add(new Option("warehouse:" + w.id(), "[仓库] " + w.name(),
                        w.members().size() + " 个成员"));
            }
        }
        return List.copyOf(result);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        if (notice != null) {
            graphics.textWithWordWrap(font, notice, panelLeft(), LIST_Y, panelWidth(),
                    0xFFDDDDDD, true);
        }
    }
}
