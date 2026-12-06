# 未满盒存放坐标不核对维度

- 状态：待审核
- 模块：仓库管理
- 类型：结果与契约不符（现以任务实验开关 `checkPartialBoxDimension` 包装）
- 发现于：独立分类、组合分类，解析未满盒存放点，提交 `ad9f456`（alpha.424，2026-12-06 02:42）

## 现象
`WarehouseLocations.partialBoxPoint` 默认只取坐标的 XYZ，不检查配置维度；玩家在其他维度时会把同一 XYZ 当作目标。开关开启时才在维度不符时抛出“未满盒存放点位于 X，与当前维度不符”。同一类中的 `taskPoint` 已无条件核对维度。

## 违反的契约或缺失的能力
- [仓库管理](../modules/warehouse-management.md) 第 2 节“解析范围”：将位置引用解析到对应世界和维度。
- 根规范将“跨维度坐标漏检”列为契约缺陷示例。

## 建议方案
解析单点时固定核对维度（与 `taskPoint` 一致，未限定维度沿用原规则），删除 `checkPartialBoxDimension` 字段、UI 入口与旧分支；旧配置读取时移除。保留 `WarehousePartialBoxDimensionTest` 并改为无开关断言。

## 影响范围
独立分类、组合分类的未满盒位置；配置在其他维度的点位会从“去错误位置”变为报错。
