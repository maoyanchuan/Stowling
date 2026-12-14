(() => {
    "use strict";
    /** @param {object} point @param {object} bounds @returns {boolean} */
    function contains(point, bounds) {
        return point.x >= Math.min(bounds.firstX, bounds.secondX) && point.x <= Math.max(bounds.firstX, bounds.secondX)
            && point.y >= Math.min(bounds.firstY, bounds.secondY) && point.y <= Math.max(bounds.firstY, bounds.secondY)
            && point.z >= Math.min(bounds.firstZ, bounds.secondZ) && point.z <= Math.max(bounds.firstZ, bounds.secondZ);
    }
    /** @param {object} container @param {object} area @returns {number} */
    function match(container, area) {
        if (container.dimension !== area.dimension) return -1;
        return area.bounds.findIndex(bound => container.positions.some(point => contains(point, bound)));
    }
    /** @param {object} container @param {Array<object>} areas @param {string} selected @returns {string} */
    function partition(container, areas, selected = "") {
        let zone = "";
        let region = "";
        for (const area of areas) {
            const index = match(container, area);
            if (index < 0) continue;
            const label = area.label || area.name;
            if (area.id.startsWith("category-zone:")) {
                const group = area.bindingNames?.[index];
                const name = group && group !== label ? `${label} · ${group}` : label;
                if (area.id === selected) return name;
                zone ||= name;
            } else if (!region || area.id === selected) {
                region = label;
            }
        }
        return zone || region || "未分区";
    }
    /** @param {object} snapshot @param {object} filters @returns {Array<object>} */
    function containers(snapshot, filters = {}) {
        const area = (snapshot.areas || []).find(value => value.id === filters.areaId);
        const unique = new Map();
        for (const container of snapshot.containers || []) {
            if (area && match(container, area) < 0) continue;
            unique.set(container.id, container);
        }
        return Array.from(unique.values());
    }
    /** @param {Array<object>} values @param {string} query @returns {Array<object>} */
    function aggregate(values, query = "") {
        const items = new Map();
        const search = query.trim().toLowerCase();
        for (const container of values) {
            for (const entry of container.items) {
                const previous = items.get(entry.key) || {...entry, loose: 0, boxed: 0, boxCount: 0, locations: []};
                previous.loose += entry.loose;
                previous.boxed += entry.boxed;
                previous.boxCount += entry.boxCount ?? 0;
                previous.total = previous.loose + previous.boxed;
                previous.locations.push({container, loose: entry.loose, boxCount: entry.boxCount ?? 0});
                items.set(entry.key, previous);
            }
        }
        return Array.from(items.values()).filter(item => !search
            || `${item.name} ${item.itemId}`.toLowerCase().includes(search))
            .sort((first, second) => second.total - first.total
                || first.name.localeCompare(second.name));
    }
    globalThis.StowlingWarehouseModel = Object.freeze({contains, containers, aggregate, partition});
})();
