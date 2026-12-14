(() => {
    "use strict";

    const unit = 26;
    const names = {chest: "双箱", single: "小箱子",
        barrel: "木桶", slab: "半砖", stairs: "楼梯", checker: "附着方块", direct: "展示方块",
        glass: "玻璃", quartz: "方块"};
    const directions = {ArrowLeft: [-1, 0], ArrowRight: [1, 0],
        ArrowUp: [0, -1], ArrowDown: [0, 1]};
    const paletteGroups = [
        {label: "容器", items: ["single", "barrel"]},
        {label: "建筑", items: ["quartz", "glass", "slab", "stairs"]},
        {label: "标记", items: ["direct", "checker"]}
    ];
    const hint = "点击或拖动空格放置；右键可旋转楼梯、切半砖、拆双箱或快速删除普通方块。";

    /** @param {string} tag @param {object} attrs @returns {SVGElement} */
    function svgElement(tag, attrs) {
        const el = document.createElementNS("http://www.w3.org/2000/svg", tag);
        for (const [key, value] of Object.entries(attrs)) el.setAttribute(key, value);
        return el;
    }

    /** @param {HTMLElement} root @param {(positions: object, size: object|null) => void} changed
     * @param {(info: object|null) => void} [onInspect]
     * @returns {object} */
    function create(root, changed, onInspect = null) {
        const figure = root.querySelector(".classic-slice");
        const feedback = figure.querySelector(".classic-hint");
        const board = figure.querySelector(".classic-board");
        const svg = document.querySelector("#classic-slice-art").content.firstElementChild
            .cloneNode(true);
        const grid = svg.querySelector(".classic-grid");
        const reserved = svgElement("g", {class: "reserved-display-cells", "pointer-events": "none"});
        grid.after(reserved);
        const blocksOverlay = svgElement("g", {class: "blocks-overlay", "pointer-events": "none"});
        reserved.after(blocksOverlay);
        const hoverCell = svgElement("rect", {class: "hover-cell", width: unit, height: unit,
            "pointer-events": "none"});
        hoverCell.style.display = "none";
        blocksOverlay.after(hoverCell);
        const cursor = svgElement("rect", {class: "placement-cursor", width: unit, height: unit,
            "pointer-events": "none", fill: "none", stroke: "var(--accent)", "stroke-width": 2});
        svg.append(cursor);
        grid.setAttribute("role", "button");
        grid.setAttribute("aria-label", "放置方块，方向键选格，回车放置");
        const undo = figure.querySelector(".classic-undo");
        const redo = figure.querySelector(".classic-redo");
        const remove = figure.querySelector(".classic-delete");
        const replaceBtn = figure.querySelector(".classic-replace");
        const zoomOut = figure.querySelector(".classic-zoom-out");
        const zoomReset = figure.querySelector(".classic-zoom-reset");
        const zoomIn = figure.querySelector(".classic-zoom-in");
        const zoomFit = figure.querySelector(".classic-zoom-fit");
        let picked = null;
        let paletteDrag = null;
        let paintStroke = null;
        let eraseStroke = null;
        const columnInput = figure.querySelector(".classic-columns");
        const rowInput = figure.querySelector(".classic-rows");
        const resize = figure.querySelector(".classic-resize");
        let size = null;
        let history = [];
        let redoStack = [];
        let columns = 0;
        let rows = 0;
        let origin = {};
        let extent = "";
        let zoom = 1;
        svg.setAttribute("role", "group");
        svg.setAttribute("aria-label", "经典单片方格编辑区");
        board.append(svg);
        const target = svgElement("rect", {height: unit, "pointer-events": "none"});
        target.style.display = "none";
        svg.append(target);

        const ghost = svgElement("use", {"pointer-events": "none", opacity: .8});
        ghost.style.display = "none";
        const palette = figure.querySelector(".classic-palette");
        let selected = "single";
        let cellX = 0;
        let cellY = 0;
        const defaults = new Map();
        const pieces = new Map();
        let positions = {};
        let drag = null;
        let locked = true;
        let hoveredPos = null;

        /** @param {SVGGElement} node @param {boolean} shown @returns {void} */
        function showSupportBadge(node, shown) {
            const badge = node.querySelector(".support-badge");
            if (!shown) {
                badge?.remove();
            } else if (!badge) {
                node.lastElementChild.before(svgElement("use", {href: "#checker",
                    class: "support-badge", transform: "translate(13 0) scale(.5)",
                    "pointer-events": "none", "aria-hidden": "true"}));
            }
        }

        /** @param {number} x @param {number} y @returns {object|null} */
        function pieceAt(x, y) {
            for (const piece of pieces.values()) {
                if (piece.visible && piece.y === y && x >= piece.x && x < piece.x + piece.width) {
                    return piece;
                }
            }
            return null;
        }

        /** @param {number|null} x @param {number|null} y @returns {void} */
        function emitInspect(x, y) {
            if (!onInspect) return;
            if (x === null || y === null || x < 0 || y < 0 || x >= columns || y >= rows) {
                const current = pieces.get(picked);
                if (current?.visible) {
                    onInspect({x: current.x, y: current.y, piece: current, selected: true});
                } else {
                    onInspect(null);
                }
                return;
            }
            onInspect({x, y, piece: pieceAt(x, y), selected: false});
        }

        /** @returns {void} */
        function applyZoom() {
            const w = columns * unit;
            if (w > 0) svg.style.setProperty("--board-width", Math.round(w * 1.5 * zoom) + "px");
            if (zoomReset) zoomReset.textContent = `${Math.round(zoom * 100)}%`;
            if (zoomOut) zoomOut.disabled = zoom <= 0.5;
            if (zoomIn) zoomIn.disabled = zoom >= 3;
        }

        /** @param {number} nextZoom @returns {void} */
        function setZoom(nextZoom) {
            zoom = Math.max(0.5, Math.min(3, Math.round(nextZoom * 20) / 20));
            applyZoom();
        }

        /** @returns {void} */
        function fit() {
            if (!columns || !rows) return;
            const availW = Math.max(160, board.clientWidth - 32);
            const availH = Math.max(160, board.clientHeight - 32);
            const baseW = columns * unit * 1.5;
            const baseH = rows * unit * 1.5;
            const target = Math.min(availW / baseW, availH / baseH);
            setZoom(Math.max(0.75, Math.min(2.5, target)));
        }

        zoomOut?.addEventListener("click", () => setZoom(zoom - 0.25));
        zoomIn?.addEventListener("click", () => setZoom(zoom + 0.25));
        zoomReset?.addEventListener("click", () => setZoom(1));
        zoomFit?.addEventListener("click", fit);
        board.addEventListener("wheel", event => {
            if (!event.ctrlKey || !columns) return;
            event.preventDefault();
            setZoom(zoom + (event.deltaY < 0 ? 0.15 : -0.15));
        }, {passive: false});

        /** @param {string} id @returns {object} */
        function makePiece(id) {
            const node = svgElement("g", {"data-piece": id, tabindex: 0, role: "button"});
            node.append(svgElement("use", {"pointer-events": "none"}));
            node.append(svgElement("rect", {class: "piece-hit", height: unit}));
            svg.append(node);
            const piece = {id, node};
            bindPiece(piece);
            return piece;
        }

        /** @param {object} piece @param {number} x @param {number} y @returns {string} */
        function coordinates(piece, x, y) {
            const z = origin.z + x;
            const range = piece.width > 1 ? `${z}…${z + piece.width - 1}` : String(z);
            const label = piece.displayLabel ? `${piece.displayLabel} · ${piece.source.blockId}`
                : piece.kind === "slab"
                ? (piece.upper ? "上半砖" : "下半砖") : names[piece.kind];
            return root.dataset.scanAxis === "Z"
                ? `${label} · X ${range} / Y ${origin.y - y} / Z ${origin.x}`
                : `${label} · X ${origin.x} / Y ${origin.y - y} / Z ${range}`;
        }

        /** @param {object} piece @param {number} x @param {number} y @returns {boolean} */
        function fits(piece, x, y) {
            if (x < 0 || x + piece.width > columns || y < 0 || y >= rows) return false;
            for (const other of pieces.values()) {
                if (other !== piece && other.y === y
                        && x < other.x + other.width && x + piece.width > other.x) return false;
            }
            return true;
        }

        /** @param {object} piece @param {number} x @param {number} y @returns {void} */
        function place(piece, x, y) {
            piece.node.setAttribute("transform", `translate(${x * unit} ${y * unit})`);
        }

        /** @param {object} next @param {string} id @param {object} value @returns {void} */
        function put(next, id, value) {
            const base = defaults.get(id);
            if (base && base.kind === value.kind && base.x === value.x && base.y === value.y
                    && base.turns === (value.turns || 0)) {
                delete next[id];
            } else {
                next[id] = value;
            }
        }

        /** @returns {void} */
        function syncReplaceButton() {
            if (!replaceBtn) return;
            const current = pieces.get(picked);
            const canReplace = !locked && current?.visible && current.width === 1
                && selected && selected !== "erase" && selected !== current.kind;
            replaceBtn.hidden = !canReplace;
            if (canReplace) {
                const label = selected === "single" ? "箱子" : names[selected];
                replaceBtn.textContent = `替换为${label}`;
            }
        }

        /** @param {string|null} id @returns {void} */
        function selectPiece(id) {
            pieces.get(picked)?.node.removeAttribute("data-selected");
            picked = id;
            pieces.get(id)?.node.setAttribute("data-selected", "");
            remove.disabled = locked || !pieces.get(id)?.visible;
            syncReplaceButton();
            if (!hoveredPos) emitInspect(null, null);
        }

        /** @param {object} next @param {string} id @returns {void} */
        function omit(next, id) {
            if (defaults.has(id)) next[id] = null;
            else delete next[id];
        }

        /** @param {object} next @param {string|null} focusId
         * @param {boolean} [record] @returns {void} */
        function apply(next, focusId, record = true) {
            if (record) {
                history.push({positions, size});
                redoStack = [];
            }
            changed(next, size);
            selectPiece(focusId);
            const focus = pieces.get(focusId)?.node || undo;
            focus.focus({preventScroll: true});
        }

        /** @param {object} next @param {string} id @param {string} kind
         * @param {number} x @param {number} y @returns {string} */
        function stageDrop(next, id, kind, x, y) {
            if (kind === "single") {
                const neighbors = Array.from(pieces.values()).filter(other => other.id !== id
                    && other.visible && other.kind === "single" && other.y === y
                    && Math.abs(other.x - x) === 1 && next[other.id] !== null
                    && next[other.id] !== undefined);
                const mate = neighbors.sort((a, b) => a.x - b.x)[0];
                if (mate) {
                    omit(next, mate.id);
                    kind = "chest";
                    x = Math.min(x, mate.x);
                }
            }
            const value = {...positions[id], kind, x, y};
            if (kind === "stairs") value.turns = pieces.get(id)?.turns || 0;
            if (kind === "slab") value.upper = Boolean(pieces.get(id)?.upper);
            put(next, id, value);
            return id;
        }

        /** @param {string} id @param {string} kind @param {number} x @param {number} y
         * @returns {void} */
        function drop(id, kind, x, y) {
            const next = {...positions};
            stageDrop(next, id, kind, x, y);
            apply(next, id);
        }

        /** @param {object} piece @returns {void} */
        function replacePiece(piece) {
            if (!piece?.visible || piece.width !== 1 || locked || drag || paletteDrag) return;
            if (!selected || selected === "erase" || selected === piece.kind) return;
            const next = {...positions};
            omit(next, piece.id);
            const newId = crypto.randomUUID();
            stageDrop(next, newId, selected, piece.x, piece.y);
            apply(next, newId);
            const label = selected === "single" ? "箱子" : names[selected];
            feedback.textContent = `已替换为${label}。`;
        }

        replaceBtn?.addEventListener("click", () => replacePiece(pieces.get(picked)));

        /** @param {object} piece @returns {void} */
        function split(piece) {
            if (locked || drag || piece.kind !== "chest") return;
            const next = {...positions};
            put(next, piece.id, {kind: "single", x: piece.x, y: piece.y});
            next[crypto.randomUUID()] = {kind: "single", x: piece.x + 1, y: piece.y};
            apply(next, piece.id);
            feedback.textContent = "已原地拆为两个小箱子。";
        }

        /** @param {object} piece @returns {void} */
        function removePiece(piece) {
            if (!piece?.visible || locked || drag || paletteDrag) return;
            const next = {...positions};
            omit(next, piece.id);
            apply(next, null);
            feedback.textContent = `已删除${names[piece.kind]}。`;
        }

        remove.addEventListener("click", () => removePiece(pieces.get(picked)));

        /** @param {object} piece @param {Event} event @returns {void} */
        function secondary(piece, event) {
            if (locked || drag || paletteDrag) return;
            event.preventDefault();
            if (piece.kind === "chest") {
                split(piece);
                return;
            }
            if (!["stairs", "slab"].includes(piece.kind)) {
                removePiece(piece);
                return;
            }
            const {id, kind, x, y} = piece;
            const next = {...positions};
            if (kind === "slab") {
                put(next, id, {kind, x, y, upper: !piece.upper});
                apply(next, id);
                feedback.textContent = piece.upper ? "已切换为上半砖。" : "已切换为下半砖。";
            } else {
                const turns = (piece.turns + 1) % 4;
                put(next, id, {kind, x, y, turns});
                apply(next, id);
                feedback.textContent = `楼梯朝向已旋转至 ${turns * 90}°。`;
            }
        }

        /** @returns {void} */
        function updatePalette() {
            for (const button of palette.querySelectorAll("button")) {
                button.disabled = locked;
                const key = button.dataset.block || button.dataset.tool;
                button.setAttribute("aria-pressed", String(key === selected));
            }
            const placing = selected && selected !== "erase";
            figure.dataset.toolMode = selected === "erase" ? "erase" : "place";
            grid.setAttribute("tabindex", placing && !locked ? "0" : "-1");
            grid.style.cursor = locked ? "" : selected === "erase" ? "not-allowed"
                : placing ? "crosshair" : "";
            cursor.style.display = document.activeElement === grid && placing && !locked
                ? "" : "none";
            cursor.setAttribute("x", cellX * unit);
            cursor.setAttribute("y", cellY * unit);
            syncReplaceButton();
        }

        for (const group of paletteGroups) {
            const heading = document.createElement("span");
            heading.className = "palette-group-label";
            heading.textContent = group.label;
            palette.append(heading);
            for (const kind of group.items) {
                const label = kind === "single" ? "箱子" : names[kind];
                const button = document.createElement("button");
                button.type = "button";
                button.dataset.block = kind;
                if (kind === "checker") button.title = "依附于支撑方块，例如展示框、火把、压力板或按钮";
                if (kind === "direct") button.title = "直接摆放方块本身作为分类物";
                const icon = svgElement("svg", {viewBox: "0 0 26 26", "aria-hidden": "true"});
                icon.append(svgElement("use", {href: "#" + kind}));
                button.append(icon, document.createTextNode(label));
                palette.append(button);
                let suppressClick = false;
                button.addEventListener("pointerdown", event => {
                    suppressClick = false;
                    if (locked || drag || paletteDrag || event.button !== 0) return;
                    paletteDrag = {kind, button, id: event.pointerId, active: false,
                        x: event.clientX, y: event.clientY};
                    button.setPointerCapture(event.pointerId);
                });
                button.addEventListener("pointermove", event => {
                    if (paletteDrag?.id !== event.pointerId) return;
                    const state = paletteDrag;
                    if (!state.active && Math.hypot(event.clientX - state.x,
                            event.clientY - state.y) < 4) return;
                    state.active = true;
                    suppressClick = true;
                    selected = kind;
                    updatePalette();
                    const point = local(event);
                    const x = Math.floor(point.x / unit);
                    const y = Math.floor(point.y / unit);
                    const inside = x >= 0 && y >= 0 && x < columns && y < rows;
                    ghost.style.display = inside ? "" : "none";
                    ghost.setAttribute("href", "#" + kind);
                    ghost.setAttribute("transform", `translate(${x * unit} ${y * unit})`);
                    ghost.setAttribute("opacity", fits({width: 1}, x, y) ? ".8" : ".28");
                    svg.append(ghost);
                });
                button.addEventListener("pointerup", event => {
                    if (paletteDrag?.id !== event.pointerId) return;
                    const active = paletteDrag.active;
                    cancelPaletteDrag();
                    if (!active) return;
                    const point = local(event);
                    insert(Math.floor(point.x / unit), Math.floor(point.y / unit));
                });
                for (const type of ["pointercancel", "lostpointercapture"]) {
                    button.addEventListener(type, event => {
                        if (paletteDrag?.id === event.pointerId) cancelPaletteDrag();
                    });
                }
                button.addEventListener("click", event => {
                    if (event.detail && suppressClick) return;
                    selected = kind;
                    updatePalette();
                    if (!pieces.get(picked)?.visible) {
                        selectPiece(null);
                        grid.focus({preventScroll: true});
                    }
                    feedback.textContent = `点击或拖动空格放置${label}，点选已有方块可拖动或一键替换。`;
                });
            }
        }

        const toolHeading = document.createElement("span");
        toolHeading.className = "palette-group-label";
        toolHeading.textContent = "工具";
        const eraserButton = document.createElement("button");
        eraserButton.type = "button";
        eraserButton.dataset.tool = "erase";
        eraserButton.className = "palette-eraser";
        eraserButton.title = "点击或按住拖过方块快速擦除（也可 Shift+点击或右键普通方块删除）";
        const eraserIcon = svgElement("svg", {viewBox: "0 0 24 24", "aria-hidden": "true"});
        eraserIcon.append(svgElement("use", {href: "#eraser"}));
        eraserButton.append(eraserIcon, document.createTextNode("橡皮擦"));
        eraserButton.addEventListener("click", () => {
            selectPiece(null);
            selected = "erase";
            updatePalette();
            feedback.textContent = "橡皮擦模式：点击或按住拖过方块即可连续删除。";
        });
        palette.append(toolHeading, eraserButton);

        /** @returns {void} */
        function cancelPaletteDrag() {
            if (!paletteDrag) return;
            const {button, id} = paletteDrag;
            paletteDrag = null;
            ghost.style.display = "none";
            if (button.hasPointerCapture(id)) button.releasePointerCapture(id);
        }

        /** @returns {void} */
        function performUndo() {
            if (locked || !history.length) return;
            redoStack.push({positions, size});
            const previous = history.pop();
            changed(previous.positions, previous.size);
            feedback.textContent = "已撤销上一步操作。";
        }

        /** @returns {void} */
        function performRedo() {
            if (locked || !redoStack.length) return;
            history.push({positions, size});
            const next = redoStack.pop();
            changed(next.positions, next.size);
            feedback.textContent = "已重做操作。";
        }

        figure.addEventListener("keydown", event => {
            if (event.key === "Escape") {
                cancelPaletteDrag();
                paintStroke = null;
                eraseStroke = null;
            }
            const tag = event.target?.tagName;
            if (locked || tag === "INPUT" || tag === "TEXTAREA") return;
            if ((event.ctrlKey || event.metaKey) && !event.altKey) {
                const key = event.key.toLowerCase();
                if (key === "z" && !event.shiftKey) {
                    event.preventDefault();
                    performUndo();
                } else if (key === "y" || (key === "z" && event.shiftKey)) {
                    event.preventDefault();
                    performRedo();
                }
            }
        });

        /** @param {number} x @param {number} y @returns {void} */
        function insert(x, y) {
            if (!selected || selected === "erase" || locked || drag) return;
            if (!fits({width: 1}, x, y)) {
                feedback.textContent = "请选择空格。";
                return;
            }
            drop(crypto.randomUUID(), selected, x, y);
        }

        /** @param {number} x @param {number} y @returns {void} */
        function strokeEraseAt(x, y) {
            const hit = pieceAt(x, y);
            if (!hit || !eraseStroke || eraseStroke.deleted.has(hit.id)) return;
            eraseStroke.deleted.add(hit.id);
            const next = {...positions};
            omit(next, hit.id);
            if (!eraseStroke.recorded) {
                history.push({positions, size});
                redoStack = [];
                eraseStroke.recorded = true;
            }
            changed(next, size);
            feedback.textContent = `已擦除 ${eraseStroke.deleted.size} 个方块。`;
        }

        /** @param {number} x @param {number} y @returns {void} */
        function strokePaintAt(x, y) {
            if (!paintStroke || !fits({width: 1}, x, y)) return;
            const key = `${x},${y}`;
            if (paintStroke.placed.has(key)) return;
            paintStroke.placed.add(key);
            const next = {...positions};
            const id = crypto.randomUUID();
            stageDrop(next, id, paintStroke.kind, x, y);
            if (!paintStroke.recorded) {
                history.push({positions, size});
                redoStack = [];
                paintStroke.recorded = true;
            }
            changed(next, size);
            selectPiece(id);
        }

        grid.addEventListener("pointerdown", event => {
            if (locked || drag || paletteDrag || event.button !== 0) return;
            const p = local(event);
            const x = Math.floor(p.x / unit);
            const y = Math.floor(p.y / unit);
            if (selected === "erase") {
                eraseStroke = {pointerId: event.pointerId, deleted: new Set(), recorded: false};
                svg.setPointerCapture(event.pointerId);
                strokeEraseAt(x, y);
                event.preventDefault();
                return;
            }
            if (selected && selected !== "single") {
                paintStroke = {pointerId: event.pointerId, kind: selected,
                    placed: new Set(), recorded: false};
                svg.setPointerCapture(event.pointerId);
                strokePaintAt(x, y);
                event.preventDefault();
            }
        });
        grid.addEventListener("click", event => {
            if (selected === "erase" || (selected && selected !== "single")) return;
            const p = local(event);
            insert(Math.floor(p.x / unit), Math.floor(p.y / unit));
        });
        grid.addEventListener("focus", updatePalette);
        grid.addEventListener("blur", () => { cursor.style.display = "none"; });
        grid.addEventListener("keydown", event => {
            if (locked || !selected || selected === "erase") return;
            if (event.key === "Enter" || event.key === " ") {
                event.preventDefault();
                insert(cellX, cellY);
                grid.focus({preventScroll: true});
            } else if (Object.hasOwn(directions, event.key)) {
                event.preventDefault();
                const [dx, dy] = directions[event.key];
                cellX = Math.max(0, Math.min(columns - 1, cellX + dx));
                cellY = Math.max(0, Math.min(rows - 1, cellY + dy));
                updatePalette();
                emitInspect(cellX, cellY);
            }
        });

        /** @param {object} piece @param {number} x @param {number} y @returns {void} */
        function commit(piece, x, y) {
            if (!fits(piece, x, y)) {
                feedback.textContent = "请放到能容纳整个构件的空格。";
                return;
            }
            if (piece.x === x && piece.y === y) return;
            drop(piece.id, piece.kind, x, y);
        }

        /** @returns {void} */
        function cancel() {
            if (!drag) return;
            const {piece, pointerId} = drag;
            drag = null;
            if (svg.hasPointerCapture(pointerId)) svg.releasePointerCapture(pointerId);
            piece.node.classList.remove("moving");
            place(piece, piece.x, piece.y);
            target.style.display = "none";
        }

        /** @param {PointerEvent} event @returns {DOMPoint} */
        function local(event) {
            return new DOMPoint(event.clientX, event.clientY)
                .matrixTransform(svg.getScreenCTM().inverse());
        }

        /** @param {PointerEvent} event @returns {object} */
        function destination(event) {
            const point = local(event);
            return {x: (point.x - drag.dx) / unit, y: (point.y - drag.dy) / unit};
        }

        /** @param {object} piece @returns {void} */
        function bindPiece(piece) {
            piece.node.addEventListener("contextmenu", event => secondary(piece, event));
            piece.node.addEventListener("focus", () => selectPiece(piece.id));
            piece.node.addEventListener("pointerdown", event => {
                if (locked || drag || paletteDrag || event.button !== 0) return;
                if (event.shiftKey) {
                    event.preventDefault();
                    removePiece(piece);
                    return;
                }
                if (selected === "erase") {
                    event.preventDefault();
                    eraseStroke = {pointerId: event.pointerId, deleted: new Set(), recorded: false};
                    svg.setPointerCapture(event.pointerId);
                    strokeEraseAt(piece.x, piece.y);
                    return;
                }
                selectPiece(piece.id);
                const point = local(event);
                drag = {piece, pointerId: event.pointerId,
                    dx: point.x - piece.x * unit, dy: point.y - piece.y * unit};
                piece.node.focus({preventScroll: true});
                svg.setPointerCapture(event.pointerId);
                piece.node.classList.add("moving");
                event.preventDefault();
            });
            piece.node.addEventListener("keydown", event => {
                if (event.key === "Escape") cancel();
                if (event.shiftKey && event.key === "F10") {
                    secondary(piece, event);
                    return;
                }
                if (event.key === "Delete" || event.key === "Backspace") {
                    event.preventDefault();
                    removePiece(piece);
                    return;
                }
                if (locked || drag || !Object.hasOwn(directions, event.key)) return;
                event.preventDefault();
                const [dx, dy] = directions[event.key];
                commit(piece, piece.x + dx, piece.y + dy);
            });
        }

        svg.addEventListener("pointermove", event => {
            const pt = local(event);
            const gx = Math.floor(pt.x / unit);
            const gy = Math.floor(pt.y / unit);
            const inside = gx >= 0 && gy >= 0 && gx < columns && gy < rows;
            if (inside) {
                hoveredPos = {x: gx, y: gy};
                hoverCell.style.display = figure.dataset.canvasMode === "areas" ? "none" : "";
                hoverCell.setAttribute("x", gx * unit);
                hoverCell.setAttribute("y", gy * unit);
                emitInspect(gx, gy);
            } else {
                hoveredPos = null;
                hoverCell.style.display = "none";
                emitInspect(null, null);
            }
            if (eraseStroke?.pointerId === event.pointerId) {
                if (inside) strokeEraseAt(gx, gy);
                return;
            }
            if (paintStroke?.pointerId === event.pointerId) {
                if (inside) strokePaintAt(gx, gy);
                return;
            }
            if (drag?.pointerId !== event.pointerId) return;
            const {x, y} = destination(event);
            const col = Math.round(x);
            const row = Math.round(y);
            target.style.display = "";
            target.setAttribute("x", col * unit);
            target.setAttribute("y", row * unit);
            target.setAttribute("width", drag.piece.width * unit);
            const valid = fits(drag.piece, col, row);
            target.setAttribute("fill", valid ? "var(--accent-soft)" : "var(--danger)");
            target.setAttribute("stroke", valid ? "var(--accent)" : "var(--danger)");
            place(drag.piece, x, y);
        });
        svg.addEventListener("pointerleave", () => {
            hoveredPos = null;
            hoverCell.style.display = "none";
            emitInspect(null, null);
        });
        svg.addEventListener("pointerup", event => {
            if (eraseStroke?.pointerId === event.pointerId) {
                if (svg.hasPointerCapture(event.pointerId)) svg.releasePointerCapture(event.pointerId);
                eraseStroke = null;
                return;
            }
            if (paintStroke?.pointerId === event.pointerId) {
                if (svg.hasPointerCapture(event.pointerId)) svg.releasePointerCapture(event.pointerId);
                paintStroke = null;
                return;
            }
            if (drag?.pointerId !== event.pointerId) return;
            const {piece} = drag;
            const {x, y} = destination(event);
            cancel();
            commit(piece, Math.round(x), Math.round(y));
        });
        for (const type of ["pointercancel", "lostpointercapture"]) {
            svg.addEventListener(type, event => {
                if (eraseStroke?.pointerId === event.pointerId) eraseStroke = null;
                if (paintStroke?.pointerId === event.pointerId) paintStroke = null;
                if (drag?.pointerId === event.pointerId) cancel();
            });
        }

        /** @returns {void} */
        function resizeCanvas() {
            if (locked || drag || paletteDrag) return;
            const inputs = [columnInput, rowInput];
            const values = inputs.map(input => Number(input.value.trim()));
            const invalid = values.findIndex((n, i) => !/^\d+$/.test(inputs[i].value.trim())
                || !Number.isSafeInteger(n * unit) || n < 1);
            if (invalid >= 0) {
                feedback.textContent = "画布列数和行数须填写正整数。";
                inputs[invalid].focus();
                return;
            }
            const [nextColumns, nextRows] = values;
            if (nextColumns === columns && nextRows === rows) return;
            history.push({positions, size});
            redoStack = [];
            changed(positions, {columns: nextColumns, rows: nextRows});
        }

        resize.addEventListener("click", resizeCanvas);
        for (const input of [columnInput, rowInput]) {
            input.addEventListener("keydown", event => {
                if (event.key === "Enter") {
                    event.preventDefault();
                    resizeCanvas();
                }
            });
        }

        /** @param {object} region @returns {void} */
        function setBounds(region) {
            const width = Math.abs(region.second.z - region.first.z) + 1;
            const height = Math.abs(region.second.y - region.first.y) + 1;
            columns = size?.columns ?? width;
            rows = size?.rows ?? height;
            origin = {x: Math.min(region.first.x, region.second.x),
                y: Math.max(region.first.y, region.second.y),
                z: Math.min(region.first.z, region.second.z)};
            const key = JSON.stringify([origin, rows, columns]);
            if (key !== extent) {
                extent = key;
                const w = columns * unit;
                const h = rows * unit;
                svg.setAttribute("viewBox", `0 0 ${w} ${h}`);
                applyZoom();
                grid.setAttribute("width", w);
                grid.setAttribute("height", h);
                cellX = Math.min(cellX, columns - 1);
                cellY = Math.min(cellY, rows - 1);
            }
            columnInput.value = String(columns);
            rowInput.value = String(rows);
            columnInput.disabled = rowInput.disabled = resize.disabled = locked;
        }

        /** @returns {void} */
        function reset() {
            cancel();
            selectPiece(null);
            history = [];
            redoStack = [];
            selected = "single";
            cellX = 0;
            cellY = 0;
            zoom = 1;
            hoveredPos = null;
            hoverCell.style.display = "none";
            applyZoom();
        }

        undo.addEventListener("click", performUndo);
        redo?.addEventListener("click", performRedo);

        /** @param {object|null} region @param {object} saved @param {boolean} stale
         * @param {boolean} preview @param {object|null} savedSize
         * @param {Iterable<object>} emptyCells @returns {void} */
        function render(region, saved, stale, preview, savedSize, emptyCells) {
            cancel();
            cancelPaletteDrag();
            figure.hidden = !region;
            locked = stale || !region;
            if (!region) return;
            size = savedSize || null;
            setBounds(region);
            reserved.replaceChildren();
            for (const {icon, x, y} of emptyCells) {
                if (x < 0 || x >= columns || y < 0 || y >= rows) continue;
                const node = svgElement("g", {transform: `translate(${x * unit} ${y * unit})`,
                    role: "img", "aria-label": `预留${names[icon]}`});
                node.append(svgElement("use", {href: "#" + icon}));
                if (icon === "direct") node.append(svgElement("use", {href: "#checker",
                    transform: "translate(13 0) scale(.5)"}));
                reserved.append(node);
            }
            positions = saved || {};
            figure.dataset.stage = stale ? "stale" : preview ? "pending" : "applied";
            const stage = stale ? "选区已变更" : preview ? "待应用" : "已应用";
            const pill = figure.querySelector(".classic-stage-pill");
            if (pill) pill.textContent = stage;
            figure.querySelector(".classic-stage").textContent =
                `${stage} · ${root.dataset.scanAxis || "X"} = ${origin.x} · `
                + `向右为 +${root.dataset.scanAxis === "Z" ? "X" : "Z"}`;
            feedback.textContent = stale ? "选区已变更，重新扫描后可移动构件。"
                : selected === "erase" ? "橡皮擦模式：点击或按住拖过方块即可连续删除。"
                : selected === "single" ? "点击空格放置箱子，点选已有方块可拖动、替换或右键拆分。" : hint;
            undo.disabled = locked || !history.length;
            if (redo) redo.disabled = locked || !redoStack.length;
            updatePalette();
            const ids = new Set([...defaults.keys(), ...Object.keys(positions)]);
            for (const [id, piece] of pieces) {
                if (!ids.has(id) || positions[id] === null) {
                    piece.node.remove();
                    pieces.delete(id);
                }
            }
            const attachments = new Set(Object.values(positions)
                .filter(value => value && (value.displayArt || value.kind) === "checker"
                    && !value.source?.displaySupport)
                .map(value => `${value.x},${value.y}`));
            for (const id of ids) {
                if (positions[id] === null) continue;
                const value = {...defaults.get(id), ...positions[id]};
                const piece = pieces.get(id) || makePiece(id);
                pieces.set(id, piece);
                Object.assign(piece, value);
                piece.displayArt = value.displayArt;
                piece.displayLabel = value.displayLabel;
                piece.turns = value.turns || 0;
                piece.upper = Boolean(value.upper);
                piece.width = piece.kind === "chest" ? 2 : 1;
                const {x, y, width, kind, node} = piece;
                const art = node.firstElementChild;
                const icon = piece.displayArt || kind;
                const adjacent = icon === "direct" && Object.values(directions).some(
                    ([dx, dy]) => attachments.has(`${x + dx},${y + dy}`));
                showSupportBadge(node, value.isSupport || adjacent);
                if (kind === "stairs" && !piece.displayArt) {
                    art.setAttribute("transform", `rotate(${piece.turns * 90} 13 13)`);
                } else {
                    art.removeAttribute("transform");
                }
                art.setAttribute("href", "#" + icon);
                art.setAttribute("x", kind === "chest" ? 2 : 0);
                art.setAttribute("y", !piece.displayArt && kind === "slab" && piece.upper
                    ? -unit / 2 : 0);
                node.lastElementChild.setAttribute("width", width * unit);
                node.dataset.kind = kind;
                piece.visible = x >= 0 && y >= 0 && x + width <= columns && y < rows;
                node.style.display = piece.visible ? "" : "none";
                place(piece, x, y);
                node.setAttribute("aria-disabled", String(locked));
                node.setAttribute("tabindex", locked || !piece.visible ? "-1" : "0");
                node.setAttribute("aria-label", coordinates(piece, x, y));
            }
            const hiddenCount = Array.from(pieces.values()).filter(piece => !piece.visible).length;
            if (hiddenCount && !locked) {
                feedback.textContent = `画布外保留了 ${hiddenCount} 个构件，扩大画布可查看。`;
            }
            selectPiece(pieces.get(picked)?.visible ? picked : null);
            if (hoveredPos) emitInspect(hoveredPos.x, hoveredPos.y);
        }

        /** @param {(layer: SVGGElement, unit: number) => void} drawer @returns {void} */
        function setOverlay(drawer) {
            blocksOverlay.replaceChildren();
            if (drawer) drawer(blocksOverlay, unit);
        }

        return {render, reset, setOverlay, fit};
    }
    window.StowlingScanCanvas = {create};
})();
