(() => {
    "use strict";

    /** @param {object} snapshot @param {number} slotIndex @param {boolean} locked
     * @returns {object} */
    function lockChange(snapshot, slotIndex, locked) {
        if (!snapshot.available || snapshot.busy) {
            throw new RangeError("请等待任务和收尾结束后调整物品锁定");
        }
        if (!Number.isInteger(slotIndex) || slotIndex < 0 || slotIndex >= 36
                || typeof locked !== "boolean") {
            throw new RangeError("请选择有效的背包栏位");
        }
        if (!snapshot.slots.some(slot => slot.index === slotIndex && slot.count > 0)) {
            throw new RangeError("请选择一组物品");
        }
        return {revision: String(snapshot.revision), slotIndex, locked};
    }

    /** @returns {number[]} */
    function slotOrder() {
        return Array.from({length: 36}, (_, index) => (index + 9) % 36);
    }

    /** @param {object} slot @param {string[]} sources @returns {string[]} */
    function slotDetails(slot, sources) {
        const details = [...(slot.tooltip || [])];
        if (slot.maxDurability > 0) {
            details.push(`耐久 ${slot.remainingDurability} / ${slot.maxDurability}`);
        }
        if (slot.count > 0) details.push(sources.length
            ? "整组已锁定 · " + sources.join("、") : "物品未锁定");
        return details;
    }

    window.StowlingBackpackModel = Object.freeze({lockChange, slotOrder, slotDetails});
})();
