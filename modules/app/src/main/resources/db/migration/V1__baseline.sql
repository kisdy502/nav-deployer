-- ==================== V1 基线：V1~V10 合并后的完整表结构 ====================
-- 已有库由 Flyway baseline-on-migrate 跳过本脚本；新库全量执行。

CREATE TABLE IF NOT EXISTS users (
    id          BIGSERIAL PRIMARY KEY,
    name        VARCHAR(64)  NOT NULL,
    age         INTEGER,
    avatar_key  VARCHAR(256),
    created_at  TIMESTAMP    NOT NULL,
    updated_at  TIMESTAMP
);

-- ============ 多楼层地图：map-info.json 每种元数据一张表 ============
-- 栅格（global.pgm 源数据）gzip 存 MinIO，DB 只存元数据与 object_key。

-- 地图主表（mapInfo 头 + global.yaml 的宽高/分辨率/origin）
CREATE TABLE IF NOT EXISTS map (
    id                BIGSERIAL PRIMARY KEY,
    map_name          VARCHAR(64)       NOT NULL UNIQUE,
    coordinate_system VARCHAR(32)       NOT NULL DEFAULT 'map',
    unit              VARCHAR(16)       NOT NULL DEFAULT 'meters',
    version           VARCHAR(32)       NOT NULL DEFAULT 'v0.0.1', -- 语义化版本，每次变更自动 +1（v0.0.9 → v0.1.0）
    status            VARCHAR(16)       NOT NULL DEFAULT 'DRAFT',  -- DRAFT / PUBLISHED（使用中，全局唯一）/ ARCHIVED
    modified_by       VARCHAR(64),
    source            VARCHAR(16)       NOT NULL DEFAULT 'LIVE',   -- LIVE / ROBOT_SYNC / IMPORT / MIGRATED
    robot_map_name    VARCHAR(64),
    resolution        DOUBLE PRECISION  NOT NULL DEFAULT 0.05,     -- 米/格
    width             INTEGER           NOT NULL DEFAULT 1,
    height            INTEGER           NOT NULL DEFAULT 1,
    origin_x          DOUBLE PRECISION  NOT NULL DEFAULT 0,
    origin_y          DOUBLE PRECISION  NOT NULL DEFAULT 0,
    origin_yaw        DOUBLE PRECISION  NOT NULL DEFAULT 0,
    object_key        VARCHAR(256),                                  -- MinIO 对象 key（gzip OccupancyGrid JSON）
    data_size         BIGINT,
    created_at        TIMESTAMP         NOT NULL,
    updated_at        TIMESTAMP
);

COMMENT ON TABLE map IS '多楼层地图主表：版本信息 + 全局栅格元数据';

-- 楼层表
CREATE TABLE IF NOT EXISTS map_floor (
    id                BIGSERIAL PRIMARY KEY,
    map_id            BIGINT            NOT NULL REFERENCES map(id) ON DELETE CASCADE,
    floor_code        VARCHAR(32)       NOT NULL,        -- 楼层唯一标识（F1 / F2）
    name              VARCHAR(128)      NOT NULL,
    elevation         DOUBLE PRECISION  NOT NULL DEFAULT 0,    -- 楼层基准高度（Z，米）
    default_max_speed DOUBLE PRECISION  NOT NULL DEFAULT 1.0,  -- 楼层默认最大速度（m/s）
    sort_order        INTEGER           NOT NULL DEFAULT 0,
    created_at        TIMESTAMP         NOT NULL,
    updated_at        TIMESTAMP,
    CONSTRAINT uk_map_floor_map_code UNIQUE (map_id, floor_code)
);

-- 点位表（waypoint：11 类词表 charge/pickup/dropoff/storage/elevator/stairs/ramp/relocation/parking/workstation/path，默认 path）
CREATE TABLE IF NOT EXISTS map_waypoint (
    id            BIGSERIAL PRIMARY KEY,
    map_id        BIGINT            NOT NULL REFERENCES map(id) ON DELETE CASCADE,
    floor_id      BIGINT            NOT NULL REFERENCES map_floor(id) ON DELETE CASCADE,
    waypoint_code VARCHAR(64)       NOT NULL,           -- WP_001
    name          VARCHAR(128),
    wp_type       VARCHAR(32)       NOT NULL DEFAULT 'path',
    x             DOUBLE PRECISION  NOT NULL,           -- map 系坐标（米）
    y             DOUBLE PRECISION  NOT NULL,
    yaw           DOUBLE PRECISION  NOT NULL DEFAULT 0, -- 朝向（弧度）
    remark        VARCHAR(256),
    created_at    TIMESTAMP         NOT NULL,
    updated_at    TIMESTAMP,
    CONSTRAINT uk_map_waypoint_map_code UNIQUE (map_id, waypoint_code)
);

-- 区域表（zoneConstraints：forbidden 禁行 / slowDown 减速 / ramp 坡道）
CREATE TABLE IF NOT EXISTS map_zone (
    id          BIGSERIAL PRIMARY KEY,
    map_id      BIGINT            NOT NULL REFERENCES map(id) ON DELETE CASCADE,
    floor_id    BIGINT            NOT NULL REFERENCES map_floor(id) ON DELETE CASCADE,
    zone_code   VARCHAR(64)       NOT NULL,             -- ZC_001
    name        VARCHAR(128)      NOT NULL,
    zone_type   VARCHAR(16)       NOT NULL,
    priority    INTEGER           NOT NULL DEFAULT 2,   -- 数字越小优先级越高
    max_speed   DOUBLE PRECISION  NOT NULL DEFAULT 0,   -- 区域内最大速度（禁行区 0）
    shape       VARCHAR(16)       NOT NULL DEFAULT 'polygon',
    vertices    TEXT              NOT NULL,             -- JSON [[x,y],...]
    height      DOUBLE PRECISION,                       -- 区域高度（米），可空
    ramp_info   TEXT,                                   -- ramp 类型：JSON {slope,direction,startElevation,endElevation}
    description VARCHAR(512),
    created_at  TIMESTAMP         NOT NULL,
    updated_at  TIMESTAMP,
    CONSTRAINT uk_map_zone_map_code UNIQUE (map_id, zone_code)
);

-- 货架表（shelves：footprint 占地多边形 + 边定义）
CREATE TABLE IF NOT EXISTS map_shelf (
    id            BIGSERIAL PRIMARY KEY,
    map_id        BIGINT            NOT NULL REFERENCES map(id) ON DELETE CASCADE,
    floor_id      BIGINT            NOT NULL REFERENCES map_floor(id) ON DELETE CASCADE,
    shelf_code    VARCHAR(64)       NOT NULL,           -- SH_001
    name          VARCHAR(128),
    vertices      TEXT              NOT NULL,           -- footprint 多边形顶点 JSON [[x,y],...]
    height        DOUBLE PRECISION  NOT NULL DEFAULT 1.8, -- 货架总高度（米）
    edges         TEXT,                                   -- 边定义 JSON [{edgeIndex,vertexStart,vertexEnd,direction?}]
    created_at    TIMESTAMP         NOT NULL,
    updated_at    TIMESTAMP,
    CONSTRAINT uk_map_shelf_map_code UNIQUE (map_id, shelf_code)
);

-- 货架层表（layers）
CREATE TABLE IF NOT EXISTS map_shelf_layer (
    id          BIGSERIAL PRIMARY KEY,
    shelf_id    BIGINT            NOT NULL REFERENCES map_shelf(id) ON DELETE CASCADE,
    layer_index INTEGER           NOT NULL DEFAULT 0,   -- 从 0 开始（底层 0）
    elevation   DOUBLE PRECISION  NOT NULL DEFAULT 0,   -- 相对楼层基准面高度偏移（米）
    access_edge INTEGER           NOT NULL DEFAULT 0,   -- 存取边索引（指向 footprint.edges）
    num_slots   INTEGER           NOT NULL DEFAULT 0,
    created_at  TIMESTAMP         NOT NULL,
    updated_at  TIMESTAMP,
    CONSTRAINT uk_map_shelf_layer_idx UNIQUE (shelf_id, layer_index)
);

-- 货架格位表（slots，含商品信息）
CREATE TABLE IF NOT EXISTS map_shelf_slot (
    id           BIGSERIAL PRIMARY KEY,
    layer_id     BIGINT            NOT NULL REFERENCES map_shelf_layer(id) ON DELETE CASCADE,
    shelf_id     BIGINT            NOT NULL REFERENCES map_shelf(id) ON DELETE CASCADE,
    slot_index   INTEGER           NOT NULL DEFAULT 0,
    x            DOUBLE PRECISION  NOT NULL,            -- 格位中心三维坐标（米）
    y            DOUBLE PRECISION  NOT NULL,
    z            DOUBLE PRECISION  NOT NULL,
    width        DOUBLE PRECISION  NOT NULL DEFAULT 0.4, -- 格位尺寸 [width,depth,height]
    depth        DOUBLE PRECISION  NOT NULL DEFAULT 0.6,
    height       DOUBLE PRECISION  NOT NULL DEFAULT 0.3,
    product_id   VARCHAR(64),                           -- 商品 id（空位为 NULL）
    product_name VARCHAR(128),
    created_at   TIMESTAMP         NOT NULL,
    updated_at   TIMESTAMP,
    CONSTRAINT uk_map_shelf_slot_idx UNIQUE (layer_id, slot_index)
);

-- 路线表（paths：from/to + 途经点位链 + 限速/避障）
-- 引用 map_waypoint 的外键必须带 ON DELETE CASCADE：删 map 时 waypoint 与 path 两条级联路径顺序不定，
-- waypoint 先删即触发 "still referenced" 500（菱形级联缺陷）。
CREATE TABLE IF NOT EXISTS map_path (
    id                       BIGSERIAL PRIMARY KEY,
    map_id                   BIGINT            NOT NULL REFERENCES map(id) ON DELETE CASCADE,
    floor_id                 BIGINT            NOT NULL REFERENCES map_floor(id) ON DELETE CASCADE,
    path_code                VARCHAR(64)       NOT NULL, -- PATH_001
    name                     VARCHAR(128),
    from_waypoint_id         BIGINT            NOT NULL REFERENCES map_waypoint(id) ON DELETE CASCADE,
    to_waypoint_id           BIGINT            NOT NULL REFERENCES map_waypoint(id) ON DELETE CASCADE,
    is_bidirectional         BOOLEAN           NOT NULL DEFAULT TRUE,
    max_speed                DOUBLE PRECISION,           -- 空 = 使用楼层 default_max_speed
    enable_obstacle_avoidance BOOLEAN          NOT NULL DEFAULT TRUE,
    status                   VARCHAR(16)       NOT NULL DEFAULT 'DRAFT', -- DRAFT / DEPLOYED / DISABLED
    created_at               TIMESTAMP         NOT NULL,
    updated_at               TIMESTAMP,
    CONSTRAINT uk_map_path_map_code UNIQUE (map_id, path_code)
);

-- 路线段表（paths 相邻点位之间的段；曲线能力合并于此）
CREATE TABLE IF NOT EXISTS map_path_segment (
    id                  BIGSERIAL PRIMARY KEY,
    path_id             BIGINT            NOT NULL REFERENCES map_path(id) ON DELETE CASCADE,
    seq                 INTEGER           NOT NULL,      -- 从 1 开始
    source_waypoint_id  BIGINT            NOT NULL REFERENCES map_waypoint(id) ON DELETE CASCADE,
    target_waypoint_id  BIGINT            NOT NULL REFERENCES map_waypoint(id) ON DELETE CASCADE,
    segment_type        VARCHAR(16)       NOT NULL DEFAULT 'STRAIGHT', -- STRAIGHT / CURVE
    control_points      TEXT,                            -- CURVE 时 JSON [{x,y},...]，1~2 个贝塞尔控制点
    max_speed           DOUBLE PRECISION,                -- 段级限速（空 = 用路线限速/楼层默认）
    back_up             BOOLEAN           NOT NULL DEFAULT FALSE,
    reverse             BOOLEAN           NOT NULL DEFAULT FALSE,
    created_at          TIMESTAMP         NOT NULL,
    updated_at          TIMESTAMP,
    CONSTRAINT uk_map_path_segment_seq UNIQUE (path_id, seq)
);

-- 楼层间连接表（interFloorConnections：elevator / stairs / ramp）
CREATE TABLE IF NOT EXISTS map_inter_floor_conn (
    id          BIGSERIAL PRIMARY KEY,
    map_id      BIGINT            NOT NULL REFERENCES map(id) ON DELETE CASCADE,
    conn_code   VARCHAR(64)       NOT NULL,             -- CONN_001
    name        VARCHAR(128),
    conn_type   VARCHAR(16)       NOT NULL,             -- elevator / stairs / ramp
    connections TEXT              NOT NULL,             -- JSON [{floorId,waypointId}]（楼层/点位编码）
    capacity    DOUBLE PRECISION,                       -- 载重限制（kg，空 = 无限制）
    max_speed   DOUBLE PRECISION,                       -- 通道内最大速度（m/s）
    ramp_info   TEXT,                                   -- ramp 类型：JSON {slope,length,surface}
    created_at  TIMESTAMP         NOT NULL,
    updated_at  TIMESTAMP,
    CONSTRAINT uk_map_inter_floor_conn_code UNIQUE (map_id, conn_code)
);

CREATE INDEX IF NOT EXISTS idx_map_floor_map ON map_floor(map_id);
CREATE INDEX IF NOT EXISTS idx_map_waypoint_floor ON map_waypoint(floor_id);
CREATE INDEX IF NOT EXISTS idx_map_zone_floor ON map_zone(floor_id);
CREATE INDEX IF NOT EXISTS idx_map_shelf_floor ON map_shelf(floor_id);
CREATE INDEX IF NOT EXISTS idx_map_path_floor ON map_path(floor_id);
CREATE INDEX IF NOT EXISTS idx_map_path_segment_path ON map_path_segment(path_id);
CREATE INDEX IF NOT EXISTS idx_map_inter_floor_conn_map ON map_inter_floor_conn(map_id);

-- ============ 移动任务 ============
CREATE TABLE IF NOT EXISTS move_task (
    id             BIGSERIAL PRIMARY KEY,
    task_no        VARCHAR(64)      NOT NULL UNIQUE,  -- follow_edge command_id，uuid
    task_type      VARCHAR(16)      NOT NULL,         -- TO_POINT / GOAL / FOLLOW_PATH
    status         VARCHAR(16)      NOT NULL,         -- CREATED/DISPATCHED/EXECUTING/SUCCEEDED/FAILED/CANCELLED/TIMEOUT
    point_id       BIGINT,
    path_id        BIGINT,
    goal_x         DOUBLE PRECISION,
    goal_y         DOUBLE PRECISION,
    goal_theta     DOUBLE PRECISION,
    current_x      DOUBLE PRECISION,
    current_y      DOUBLE PRECISION,
    current_theta  DOUBLE PRECISION,
    agv_state      VARCHAR(32),
    error_message  VARCHAR(512),
    goal_id        VARCHAR(64),                       -- rosbridge send_action_goal 的 id
    segment_seq    INTEGER,                           -- FOLLOW_PATH 当前段（从 1 开始）
    segment_total  INTEGER,
    created_at     TIMESTAMP        NOT NULL,
    updated_at     TIMESTAMP,
    finished_at    TIMESTAMP,
    source         VARCHAR(128)     NOT NULL DEFAULT 'manual', -- manual=手动; rms:<task_id>=RMS下发; charge:<chargeId>=充电内部导航
    waypoint_id    BIGINT,                            -- TO_WAYPOINT 任务目标点位（map_waypoint.id）
    route_summary  VARCHAR(500)
);

COMMENT ON COLUMN move_task.source IS '来源标识: manual=手动; rms:<task_id>=RMS下发; charge:<chargeId>=充电内部导航';
COMMENT ON COLUMN move_task.waypoint_id IS 'TO_WAYPOINT 任务目标点位（map_waypoint.id）';

CREATE TABLE IF NOT EXISTS move_task_segment (
    id BIGSERIAL PRIMARY KEY,
    task_id BIGINT NOT NULL,
    seq INT NOT NULL,
    source_code VARCHAR(64),
    target_code VARCHAR(64),
    target_x DOUBLE PRECISION,
    target_y DOUBLE PRECISION,
    edge_type VARCHAR(32),
    max_speed DOUBLE PRECISION,
    status VARCHAR(32) NOT NULL,
    message VARCHAR(500),
    created_at TIMESTAMP DEFAULT now(),
    finished_at TIMESTAMP,
    UNIQUE (task_id, seq)
);
CREATE INDEX IF NOT EXISTS idx_move_task_segment_task ON move_task_segment (task_id);

-- ============ RMS 任务执行记录：跨重启可查 ============
-- 状态/语义与 RmsTaskStatus 对齐（idle/running/paused/completed/failed/canceled/...）。
CREATE TABLE IF NOT EXISTS rms_task (
    task_id                 VARCHAR(128) PRIMARY KEY,
    action_id               VARCHAR(32),
    task_type               VARCHAR(32),
    task_template_type      VARCHAR(64),
    template_code           VARCHAR(64),
    template_id             VARCHAR(64),
    parameters              TEXT,                            -- 原始 parameters JSON 快照
    status                  VARCHAR(32)      NOT NULL,
    message                 VARCHAR(1024),                   -- 终态原因（随 result_report 上报）
    dest_x                  DOUBLE PRECISION,
    dest_y                  DOUBLE PRECISION,
    dest_yaw                DOUBLE PRECISION,
    dest_topo_name          VARCHAR(64),
    internal_move_task_id   BIGINT,
    internal_charge_task_id BIGINT,
    created_at              TIMESTAMP        NOT NULL,
    started_at              TIMESTAMP,
    finished_at             TIMESTAMP,
    target_label            VARCHAR(100)
);

CREATE INDEX IF NOT EXISTS idx_rms_task_created_at ON rms_task (created_at DESC);
