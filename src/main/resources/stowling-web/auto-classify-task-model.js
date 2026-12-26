(() => {
    "use strict";

    const DEFAULT_CACHE_POLICY = Object.freeze({
        enabled: false,
        mode: "PACK_FIRST",
        thresholdPercent: 80,
        emptyBoxSourceRef: "",
        packingMode: "SAME_ITEM"
    });
    const PACKING_MODES = Object.freeze(["SAME_ITEM", "MIXED_ITEM"]);
    const COLLECTION_PRIORITIES = Object.freeze([
        "NORMAL",
        "URGENT"
    ]);
    const INTEGER_PATTERN = /^\d+$/;
    const DEFAULT_REMAINDER_POLICY = Object.freeze({
        unclassifiableEnabled: false, unclassifiableDestinationRef: null,
        overflowEnabled: false, overflowDestinationRef: null, overflowPackingEnabled: false
    });

    /** @param {unknown} values @returns {Array<string>} */
    function uniqueRefs(values) {
        if (!Array.isArray(values)) return [];
        const seen = new Set();
        const result = [];
        for (const value of values) {
            const text = String(value ?? "").trim();
            if (!text || seen.has(text)) continue;
            seen.add(text);
            result.push(text);
        }
        return result;
    }

    /** @param {object} value @param {string} kind @param {object | null} [item] @returns {object} */
    function remainderPolicy(value, kind, item = null) {
        const policy = {...DEFAULT_REMAINDER_POLICY, ...value};
        if (kind === "CLASSIFICATION") {
            let overflowDestinationRefs;
            let unclassifiableDestinationRef;
            if (Array.isArray(value?.overflowDestinationRefs)) {
                overflowDestinationRefs = uniqueRefs(value.overflowDestinationRefs);
                unclassifiableDestinationRef = String(value?.unclassifiableDestinationRef ?? "").trim() || null;
            } else {
                const legacyRefs = [];
                if (item?.overflowEnabled && item?.overflowDestinationRef) {
                    legacyRefs.push(item.overflowDestinationRef);
                }
                if (policy.overflowEnabled && policy.overflowDestinationRef) {
                    legacyRefs.push(policy.overflowDestinationRef);
                }
                overflowDestinationRefs = uniqueRefs(legacyRefs);
                const explicitUnclassifiable = String(value?.unclassifiableDestinationRef ?? "").trim();
                unclassifiableDestinationRef = explicitUnclassifiable
                    || (policy.overflowEnabled && policy.overflowDestinationRef
                        ? String(policy.overflowDestinationRef).trim() : null);
            }
            return {
                overflowDestinationRefs,
                unclassifiableDestinationRef
            };
        }
        return {
            unclassifiableEnabled: policy.unclassifiableEnabled,
            unclassifiableDestinationRef: policy.unclassifiableDestinationRef,
            overflowEnabled: policy.overflowEnabled,
            overflowDestinationRef: policy.overflowDestinationRef,
            overflowPackingEnabled: policy.overflowPackingEnabled
        };
    }

    /**
     * @param {string} type
     * @param {unknown} id
     * @returns {string}
     */
    function reference(type, id) {
        const normalizedId = String(id ?? "").trim();
        return normalizedId === "" ? "" : `${type}:${normalizedId}`;
    }

    /**
     * @param {unknown} value
     * @param {string} expectedType
     * @returns {string}
     */
    function referencedId(value, expectedType) {
        const text = String(value ?? "").trim();
        const separator = text.indexOf(":");
        if (separator <= 0 || separator === text.length - 1) {
            return "";
        }
        const type = text.slice(0, separator);
        return type === expectedType ? text.slice(separator + 1).trim() : "";
    }

    /** @param {string} [kind] @returns {object} */
    function newDraft(kind = "COMBINED") {
        return {
            id: "",
            coordinateId: "",
            pickupRadius: "",
            detectionIntervalSeconds: "5",
            cacheLocationRef: "",
            cachePolicy: {...DEFAULT_CACHE_POLICY},
            classificationAreas: [],
            collectionPriority: "NORMAL",
            enabled: false,
            overflowEnabled: false,
            overflowDestinationRef: "",
            robotWarehouseMixedBoxes: true,
            remainderPolicy: remainderPolicy(DEFAULT_REMAINDER_POLICY, kind),
            cleanupDestinationRef: "",
            ...(kind === "CLASSIFICATION" ? {cleanupReturnToSource: true} : {}),
            facilities: {},
            collectionEnabled: kind !== "CLASSIFICATION",
            classificationEnabled: kind !== "PICKUP",
            ...(kind !== "COMBINED" ? {kind} : {}),
            ...(kind === "CLASSIFICATION" ? {sourceBoxPreprocessingEnabled: false} : {}),
            ...(kind !== "COMBINED" ? {followUpEnabled: false,
                followUpTaskRef: "", followUpDelaySeconds: "30"} : {})
        };
    }

    /**
     * @param {object} item
     * @returns {object}
     */
    function detectionRefValue(raw) {
        const text = String(raw ?? "").trim();
        if (!text) return "";
        if (text.startsWith("coordinate:") || text.startsWith("region:")) return text;
        return reference("coordinate", text);
    }

    function normalizeCachePolicy(raw) {
        const policy = {...DEFAULT_CACHE_POLICY, ...(raw && typeof raw === "object" ? raw : {})};
        return {
            enabled: policy.enabled === true,
            mode: policy.mode || "PACK_FIRST",
            thresholdPercent: Number.isInteger(policy.thresholdPercent)
                ? policy.thresholdPercent : Number(policy.thresholdPercent ?? 80),
            emptyBoxSourceRef: String(policy.emptyBoxSourceRef || "").trim(),
            packingMode: PACKING_MODES.includes(policy.packingMode)
                ? policy.packingMode : "SAME_ITEM"
        };
    }

    function draftFromTask(item) {
        const detection = item?.detection && typeof item.detection === "object"
            ? item.detection
            : {};
        const regionDetection = referencedId(detection.coordinateRef, "region");
        const coordDetection = referencedId(detection.coordinateRef, "coordinate");
        return {
            id: String(item?.id ?? ""),
            coordinateId: regionDetection ? reference("region", regionDetection) : coordDetection,
            detectionIntervalSeconds: String(detection.intervalSeconds ?? 5),
            pickupRadius: regionDetection || detection.pickupRadius === undefined
                || detection.pickupRadius === null
                ? ""
                : String(detection.pickupRadius),
            cacheLocationRef: String(item?.cacheLocationRef || ""),
            cachePolicy: normalizeCachePolicy(item?.cachePolicy),
            classificationAreas: Array.isArray(item?.classificationAreas)
                ? item.classificationAreas.map((area) => ({
                    categoryZoneId: referencedId(area?.categoryZoneRef, "folder")
                        ? area.categoryZoneRef : referencedId(area?.categoryZoneRef, "category-zone")
                }))
                : [],
            collectionPriority: "NORMAL",
            enabled: item?.enabled === true,
            overflowEnabled: item?.overflowEnabled === true,
            overflowDestinationRef: String(item?.overflowDestinationRef || ""),
            robotWarehouseMixedBoxes: item?.robotWarehouseMixedBoxes !== false,
            remainderPolicy: remainderPolicy(item?.remainderPolicy, item?.kind, item),
            cleanupDestinationRef: !item?.cleanupPolicy?.destinationRef
                || item?.cleanupPolicy?.destinationRef === item?.cacheLocationRef
                ? "" : String(item.cleanupPolicy.destinationRef),
            ...(item?.kind === "CLASSIFICATION" ? {
                cleanupReturnToSource: !item?.cleanupPolicy?.destinationRef
                    || item?.cleanupPolicy?.destinationRef === item?.cacheLocationRef
            } : {}),
            facilities: item?.cleanupPolicy || {},
            collectionEnabled: item?.collectionEnabled === true,
            classificationEnabled: item?.classificationEnabled === true,
            ...(item?.kind && item.kind !== "COMBINED" ? {kind: item.kind} : {}),
            ...(item?.kind === "CLASSIFICATION" ? {
                sourceBoxPreprocessingEnabled: item.sourceBoxPreprocessingEnabled === true} : {}),
            ...(item?.kind === "PICKUP" || item?.kind === "CLASSIFICATION" ? {
                followUpEnabled: item.followUpEnabled ?? (item.kind === "PICKUP" && Boolean(item.followUpTaskRef)),
                followUpTaskRef: item.followUpTaskRef || "",
                followUpDelaySeconds: String(item.followUpDelaySeconds ?? 30)} : {})
        };
    }

    /**
     * @param {unknown} resources
     * @param {string} key
     * @returns {Array<object>}
     */
    function resourceList(resources, key) {
        const value = resources?.[key];
        return Array.isArray(value) ? value : [];
    }

    /**
     * @param {unknown} resources
     * @param {string} key
     * @param {string} id
     * @returns {boolean}
     */
    function resourceExists(resources, key, id) {
        return resourceList(resources, key).some(
            (resource) => String(resource?.id ?? "") === id
        );
    }

    /**
     * @param {unknown} value
     * @returns {number | null}
     */
    function parsedRadius(value) {
        const text = String(value ?? "").trim();
        if (!INTEGER_PATTERN.test(text)) {
            return null;
        }
        const radius = Number(text);
        return Number.isInteger(radius) && radius >= 1 && radius <= 64
            ? radius
            : null;
    }

    /** @param {unknown} value @param {number} min @param {number} max @returns {boolean} */
    function validSeconds(value, min, max) {
        const text = String(value ?? "").trim();
        return INTEGER_PATTERN.test(text) && Number(text) >= min && Number(text) <= max;
    }

    /**
     * @param {object} draft
     * @param {unknown} resources
     * @returns {Array<string>}
     */
    function validateDraft(draft, resources) {
        const errors = [];
        const policy = {...DEFAULT_CACHE_POLICY, ...draft?.cachePolicy};
        const threshold = Number(policy.thresholdPercent);
        if (typeof policy.enabled !== "boolean") {
            errors.push("打包缓存开关需为布尔值");
        }
        if (!["PACK_FIRST", "CLASSIFY_FIRST"].includes(policy.mode)) {
            errors.push("请选择缓存打包优先或分类优先");
        }
        if (!Number.isInteger(threshold)
            || threshold < 1 || threshold > 100) {
            errors.push("缓存容量阈值必须为 1 到 100 的整数百分比");
        }
        if (draft?.kind === "PICKUP" && policy.enabled) {
            if (!PACKING_MODES.includes(policy.packingMode || "SAME_ITEM")) {
                errors.push("请选择有效的缓存区打包方式");
            }
            const emptyBoxRef = String(policy.emptyBoxSourceRef || "").trim();
            if (!emptyBoxRef) {
                errors.push("开启缓存区打包后请选择空盒位置");
            } else if (!cacheLocations(resources).some(item => item.id === emptyBoxRef)) {
                errors.push("所选空盒位置不存在，请重新选择");
            }
        }
        if (draft?.kind !== "CLASSIFICATION") {
            if (!validSeconds(draft?.detectionIntervalSeconds ?? 5, 1, 60)) {
                errors.push("掉落物检测间隔需为 1 至 60 秒");
            }
            const rawDetection = String(draft?.coordinateId ?? "").trim();
            const detectionRef = detectionRefValue(rawDetection);
            const regionId = referencedId(detectionRef, "region");
            const coordinateId = referencedId(detectionRef, "coordinate");
            if (rawDetection === "") {
                errors.push("请选择掉落物检测位置");
            } else if (regionId) {
                if (!resourceExists(resources, "regions", regionId)) {
                    errors.push("所选掉落物检测区域不存在，请刷新后重试");
                }
            } else if (!coordinateId || !resourceExists(resources, "coordinates", coordinateId)) {
                errors.push("所选掉落物检测点不存在，请刷新后重试");
            }

            const radius = String(draft?.pickupRadius ?? "").trim();
            if (!regionId && radius && parsedRadius(radius) === null) {
                errors.push("任务覆盖半径需为 1 到 64 格");
            }
        }

        const supportsFollowUp = draft?.kind === "PICKUP" || draft?.kind === "CLASSIFICATION";
        if (supportsFollowUp && typeof draft.followUpEnabled !== "boolean") {
            errors.push("任务结束后创建任务开关需为布尔值");
        }
        if (supportsFollowUp && draft.followUpEnabled
            && !validSeconds(draft?.followUpDelaySeconds ?? 30, 0, 86400)) {
            errors.push("创建任务倒计时需为 0 至 86400 秒");
        }

        const cache = String(draft?.cacheLocationRef || "");
        const sourceLabel = draft?.kind === "CLASSIFICATION" ? "物品来源" : "缓存位置";
        validateRemainders(draft, resources, errors);
        const boxes = draft?.facilities?.emptyBoxWarehouse;
        if (draft?.kind === "CLASSIFICATION" && boxes?.enabled) {
            const places = [...(resources?.coordinates || []).map(item => "coordinate:" + item.id),
                ...(resources?.regions || []).map(item => "region:" + item.id)];
            if (!places.includes(boxes.warehouseRef)) errors.push("请选择有效的空盒仓库");
            if (boxes.warehouseRef === cache) errors.push("空盒仓库和物品来源必须使用不同的位置");
            if (!Number.isInteger(boxes.cacheLimit) || boxes.cacheLimit < 0
                || boxes.cacheLimit > 3456) errors.push("缓存空盒保留数量必须为 0 到 3456 的整数");
        }
        if (!cache) {
            errors.push(`请选择${sourceLabel}`);
        } else if (!cacheLocations(resources).some(item => item.id === cache)) {
            errors.push(`所选${sourceLabel}不存在，请重新选择`);
        }
        if (draft?.kind === "CLASSIFICATION") {
            if (draft.cleanupReturnToSource === false) {
                const cleanupRef = String(draft.cleanupDestinationRef || "").trim();
                if (!cleanupRef || !cacheLocations(resources).some(item => item.id === cleanupRef)) {
                    errors.push("请选择有效的中断存放位置");
                }
            }
        } else {
            if (typeof draft?.robotWarehouseMixedBoxes !== "boolean"
                && draft?.robotWarehouseMixedBoxes !== undefined) {
                errors.push("机器人仓库储存方式需为布尔值");
            }
            if (draft?.overflowEnabled && !robotWarehouseLocations(resources)
                    .some(item => item.id === draft.overflowDestinationRef)) {
                errors.push("请选择有效的机器人仓库区域");
            }
            if (draft?.overflowEnabled && draft.overflowDestinationRef === cache) {
                errors.push("机器人仓库与物品来源必须使用不同的位置");
            }
        }
        validateAreas(draft, resources, errors);

        if (draft?.collectionPriority && !COLLECTION_PRIORITIES.includes(draft.collectionPriority)) {
            errors.push("收集优先级设置无效");
        }
        if (typeof draft?.enabled !== "boolean") {
            errors.push("启用状态需为布尔值");
        }
        if (typeof draft?.collectionEnabled !== "boolean") {
            errors.push("掉落物拾取需为布尔值");
        }
        if (typeof draft?.classificationEnabled !== "boolean") {
            errors.push("后台分类需为布尔值");
        }
        return errors;
    }

    /**
     * @param {object} draft
     * @param {unknown} resources
     * @returns {object}
     */
    function payload(draft, resources) {
        const errors = validateDraft(draft, resources);
        if (errors.length > 0) {
            throw new RangeError(errors.join("；"));
        }
        const isClassification = draft.kind === "CLASSIFICATION";
        const cleanupFacilities = {...draft.facilities};
        if (isClassification) {
            delete cleanupFacilities.packingPositionRef;
        }
        const cleanupDest = isClassification
            ? (draft.cleanupReturnToSource === false ? (draft.cleanupDestinationRef || null) : null)
            : (draft.cleanupDestinationRef || null);
        return {
            enabled: draft.enabled,
            overflowEnabled: isClassification ? false : draft.overflowEnabled === true,
            overflowDestinationRef: isClassification ? "" : (draft.overflowDestinationRef || ""),
            ...(isClassification ? {} : {robotWarehouseMixedBoxes: draft.robotWarehouseMixedBoxes !== false}),
            remainderPolicy: remainderPolicy(draft.remainderPolicy, draft.kind),
            cleanupPolicy: {...cleanupFacilities, destinationRef: cleanupDest,
                resumeMode: "RESTART"},
            collectionEnabled: draft.collectionEnabled,
            classificationEnabled: draft.classificationEnabled,
            ...(draft.kind !== "CLASSIFICATION" ? (() => {
                const detRef = detectionRefValue(draft.coordinateId);
                const isRegion = detRef.startsWith("region:");
                return {detection: {
                    coordinateRef: detRef,
                    pickupRadius: isRegion ? null : parsedRadius(draft.pickupRadius),
                    intervalSeconds: Number(draft.detectionIntervalSeconds ?? 5)
                }};
            })() : {}),
            cacheLocationRef: draft.cacheLocationRef,
            cachePolicy: draft.kind === "PICKUP"
                ? (() => {
                    const p = normalizeCachePolicy(draft.cachePolicy);
                    return {
                        enabled: p.enabled,
                        mode: "PACK_FIRST",
                        thresholdPercent: p.thresholdPercent,
                        emptyBoxSourceRef: p.enabled ? p.emptyBoxSourceRef : null,
                        packingMode: p.packingMode
                    };
                })()
                : {...DEFAULT_CACHE_POLICY, ...draft.cachePolicy},
            classificationAreas: draft.classificationAreas.filter(area => area.categoryZoneId)
                .map((area) => ({
                categoryZoneRef: area.categoryZoneId.startsWith("folder:")
                    ? area.categoryZoneId : reference("category-zone", area.categoryZoneId)
            })),
            collectionPriority: "NORMAL",
            ...(draft.kind ? {kind: draft.kind} : {}),
            ...(draft.kind === "CLASSIFICATION" ? {
                sourceBoxPreprocessingEnabled: draft.sourceBoxPreprocessingEnabled === true,
                packingRecoveryStandBeforePlaceEnabled: false} : {}),
            ...(draft.kind === "PICKUP" || draft.kind === "CLASSIFICATION" ? {
                followUpEnabled: draft.followUpEnabled === true,
                followUpTaskRef: draft.followUpTaskRef || "",
                followUpDelaySeconds: validSeconds(draft.followUpDelaySeconds ?? 30, 0, 86400)
                    ? Number(draft.followUpDelaySeconds ?? 30) : 30} : {})
        };
    }

    /** @param {object} resources @returns {Array<{id: string, name: string}>} */
    function detectionLocations(resources) {
        return [
            ...resourceList(resources, "coordinates").map(item => ({
                id: reference("coordinate", item.id),
                name: "点位 · " + item.name
            })),
            ...resourceList(resources, "regions").map(item => ({
                id: reference("region", item.id),
                name: "区域 · " + item.name
            }))
        ];
    }

    /** @param {object} resources @returns {Array<{id: string, name: string, storageEnabled?: boolean, storageMode?: string}>} */
    function cacheLocations(resources) {
        return [
            ["coordinates", "coordinate", "点位"],
            ["regions", "region", "区域"],
            ["warehouses", "warehouse", "储存区"]
        ].flatMap(([key, type, name]) => resourceList(resources, key).map(item => {
            if (type !== "region") {
                return {id: reference(type, item.id), name: name + " · " + item.name};
            }
            const storageEnabled = typeof item.storageEnabled === "boolean"
                ? item.storageEnabled
                : (item.storageMode === "BOX_MIXED" || item.storageMode === "BOX_PURE");
            return {
                id: reference(type, item.id),
                name: name + " · " + item.name,
                storageEnabled,
                ...(storageEnabled ? {storageMode: item.storageMode || "NORMAL"} : {})
            };
        }));
    }

    /** @param {unknown} resources @returns {Array<{id: string, name: string}>} */
    function robotWarehouseLocations(resources) {
        return [
            ...resourceList(resources, "regions").map(item => ({
                id: reference("region", item.id), name: "容器区域 · " + item.name
            })),
            ...resourceList(resources, "warehouses").map(item => ({
                id: reference("warehouse", item.id), name: "已有仓库 · " + item.name
            }))
        ];
    }

    /** @param {object} draft @param {object} resources @param {Array<string>} errors
     * @returns {void} */
    function validateRemainders(draft, resources, errors) {
        const places = cacheLocations(resources);
        if (draft.kind === "CLASSIFICATION") {
            const policy = remainderPolicy(draft.remainderPolicy, "CLASSIFICATION");
            for (const ref of policy.overflowDestinationRefs) {
                if (!places.some(item => item.id === ref)) {
                    errors.push("请选择有效的溢出位置");
                    break;
                }
                if (ref === draft.cacheLocationRef) {
                    errors.push("溢出位置必须与物品来源分开");
                    break;
                }
            }
            const unclassifiable = policy.unclassifiableDestinationRef;
            if (unclassifiable) {
                if (!places.some(item => item.id === unclassifiable)) {
                    errors.push("请选择有效的不可分类位置");
                } else if (unclassifiable === draft.cacheLocationRef) {
                    errors.push("不可分类位置必须与物品来源分开");
                }
            }
            return;
        }
        const policy = {...DEFAULT_REMAINDER_POLICY, ...draft.remainderPolicy};
        if (typeof policy.overflowPackingEnabled !== "boolean") {
            errors.push("总溢出打包开关需为布尔值");
        }
        const destinations = [["unclassifiable", "不可分类"], ["overflow", "总溢出"]];
        for (const [key, label] of destinations) {
            if (typeof policy[`${key}Enabled`] !== "boolean") {
                errors.push(label + "开关需为布尔值");
            }
            if (!policy[`${key}Enabled`]) continue;
            const ref = policy[`${key}DestinationRef`];
            if (!places.some(item => item.id === ref)) {
                errors.push(`请选择有效的${label}存放位置`);
            } else if (ref === draft.cacheLocationRef) {
                errors.push(`${label}存放位置必须与物品来源分开`);
            }
        }
    }

    /**
     * @param {Array<string>} previousRefs
     * @param {Array<string>} selectedRefs
     * @returns {Array<string>}
     */
    function overflowLocationsFromSelection(previousRefs, selectedRefs) {
        const remaining = new Set(uniqueRefs(selectedRefs));
        const result = [];
        for (const ref of uniqueRefs(previousRefs)) {
            if (!remaining.delete(ref)) continue;
            result.push(ref);
        }
        for (const ref of remaining) result.push(ref);
        return result;
    }

    /**
     * @param {Array<{categoryZoneId: string}>} areas
     * @param {Array<string>} selectedIds
     * @returns {Array<{categoryZoneId: string}>}
     */
    function classificationAreasFromSelection(areas, selectedIds) {
        const remaining = new Set(selectedIds.filter(Boolean));
        const result = [];
        for (const area of areas) {
            if (!remaining.delete(area.categoryZoneId)) continue;
            result.push({categoryZoneId: area.categoryZoneId});
        }
        for (const id of remaining) result.push({categoryZoneId: id});
        return result;
    }

    /**
     * @param {object} draft
     * @param {unknown} resources
     * @param {Array<string>} errors
     * @returns {void}
     */
    function validateAreas(draft, resources, errors) {
        if (!draft?.classificationEnabled) return;
        const areas = draft?.classificationAreas;
        if (!Array.isArray(areas) || areas.length === 0) {
            errors.push("请至少选择一个目标分类区");
            return;
        }
        const zoneIds = new Set();
        for (const area of areas) {
            const zoneId = String(area?.categoryZoneId ?? "").trim();
            const folderId = referencedId(zoneId, "folder");
            const zone = folderId && draft.kind === "CLASSIFICATION"
                ? resources?.catalog?.folders?.find(folder => folder.id === folderId)
                : resourceList(resources, "categoryZones").find(value => String(value?.id ?? "") === zoneId);
            if (!zone) {
                errors.push("所选目标分类区不存在，请重新选择");
                continue;
            }
            if (zoneIds.has(zoneId)) {
                errors.push("同一个目标分类区不能重复选择");
            }
            zoneIds.add(zoneId);
        }
    }

    window.StowlingAutoClassifyTaskModel = Object.freeze({
        draftFromTask,
        newDraft,
        payload,
        validateDraft,
        detectionLocations,
        cacheLocations,
        robotWarehouseLocations,
        classificationAreasFromSelection,
        overflowLocationsFromSelection
    });
})();

