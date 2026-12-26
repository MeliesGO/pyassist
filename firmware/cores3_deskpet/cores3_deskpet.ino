/*
 * cores3_deskpet.ino —— CoreS3 桌面搭子固件（PyAssist 联动）
 *
 * 功能：时钟（BLE 对时）/ 桌面宠物小P / 番茄钟 / 微信通知卡片（BLE 接收）
 * BLE 协议（NUS 风格，对接 PyAssist 的 pyext.bt.write_text）：
 *   Service 6E400001-B5A3-F393-E0A9-E50E24DCCA9E
 *   RX 6E400002-...（write，手机 → 板）：
 *     "T|<epoch秒>"   对时（写 RTC，UTC+8 硬编码）
 *     "N|<标题>|<正文>" 通知卡片（微信消息等；正文允许再含 |）
 *   TX 6E400003-...（notify，板 → 手机，预留）：
 *     "RQ|T"          连接后主动请求对时
 *     "P|WORK_DONE" / "P|BREAK_DONE" / "P|START" / "P|STOP" 番茄钟事件
 * 操作：左右滑切页（时钟/宠物/番茄/通知），番茄页点按按钮，宠物页摸头互动。
 * 设计：深色底 + 品牌蓝紫渐变（#6E8AFF→#9D6EFF），与 PyAssist App 主题同源。
 */
#include <M5Unified.h>
#include <NimBLEDevice.h>

// ================= BLE UUID =================
static const char* SVC_UUID = "6e400001-b5a3-f393-e0a9-e50e24dcca9e";
static const char* RX_UUID  = "6e400002-b5a3-f393-e0a9-e50e24dcca9e";
static const char* TX_UUID  = "6e400003-b5a3-f393-e0a9-e50e24dcca9e";

// ================= 颜色（RGB888，LGFX 自动转 565） =================
static const uint32_t C_BG       = 0x12141C;
static const uint32_t C_SURFACE  = 0x1E2230;
static const uint32_t C_SURFACE2 = 0x262B3B;
static const uint32_t C_TEXT     = 0xE8EAF2;
static const uint32_t C_SUB      = 0x8A90A6;
static const uint32_t C_BRAND_A  = 0x6E8AFF;
static const uint32_t C_BRAND_B  = 0x9D6EFF;
static const uint32_t C_GREEN    = 0x4CAF50;
static const uint32_t C_RED      = 0xF44336;
static const uint32_t C_PINK     = 0xFF8A80;

// ================= 全局状态 =================
static LGFX_Sprite* spr;             // 全屏画布，防闪烁
static LGFX_Sprite* petSpr;          // 宠物 2x 超采样画布（AA 缩小上屏）

static int page = 0;                 // 0时钟 1宠物 2番茄 3通知
static const int PAGE_COUNT = 4;

static bool timeSynced = false;      // 是否已对时（RTC 是否可信）
static bool bleConnected = false;

// 宠物
enum PetMood { MOOD_IDLE, MOOD_HAPPY, MOOD_NOTIFY, MOOD_FOCUS };
static PetMood petMood = MOOD_IDLE;
static uint32_t moodUntil = 0;       // 临时表情截止时间
static uint32_t nextBlinkAt = 0;
static bool blinking = false;
static uint32_t blinkStart = 0;
static uint32_t nextHopAt = 0;
static uint32_t hopStart = 0;
static bool hopping = false;

// 番茄钟
static const uint32_t POMO_WORK_MS = 25UL * 60 * 1000;
static const uint32_t POMO_BREAK_MS = 5UL * 60 * 1000;
enum PomoState { POMO_IDLE, POMO_WORK, POMO_BREAK, POMO_PAUSED };
static PomoState pomoState = POMO_IDLE;
static uint32_t pomoRemainMs = POMO_WORK_MS;
static uint32_t pomoLastTick = 0;
static int pomoRound = 0;            // 完成的专注轮数
static uint32_t flashUntil = 0;      // 完成提醒闪屏
static bool flashOn = false;

// 通知
struct Notice { String title; String body; uint8_t hh; uint8_t mm; };
static Notice notices[3];
static int noticeCount = 0;
static uint32_t popupUntil = 0;      // 新通知浮层截止时间
static uint32_t popupStart = 0;
static bool popupActive = false;

// BLE
static NimBLECharacteristic* txChar = nullptr;
static volatile bool rxPending = false;
static String rxBuf;

// 长文本分包重组（'#i/n|片段' 帧，与 pyext.bt.write_chunked 对应）
static String reasmBuf;
static int reasmNext = 0;
static int reasmTotal = 0;
static uint32_t reasmDeadline = 0;

// ================= 工具 =================
static uint32_t lerpColor(uint32_t a, uint32_t b, float t) {
    int ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
    int br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
    int r = ar + (int)((br - ar) * t), g = ag + (int)((bg - ag) * t), bl = ab + (int)((bb - ab) * t);
    return ((uint32_t)r << 16) | ((uint32_t)g << 8) | (uint32_t)bl;
}

/** epoch（UTC 秒）→ 本地日期时间（UTC+8 硬编码，自用不做时区配置） */
static void epochToLocal(uint32_t epoch, int &Y, int &Mo, int &D, int &h, int &mi, int &s, int &wd) {
    epoch += 8UL * 3600;
    uint32_t days = epoch / 86400;
    uint32_t rem = epoch % 86400;
    h = rem / 3600; mi = (rem % 3600) / 60; s = rem % 60;
    wd = (days + 4) % 7;             // 1970-01-01 是周四
    int64_t z = (int64_t)days + 719468;
    int64_t era = (z >= 0 ? z : z - 146096) / 146097;
    uint32_t doe = (uint32_t)(z - era * 146097);
    uint32_t yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    int64_t y = (int64_t)yoe + era * 400;
    uint32_t doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    uint32_t mp = (5 * doy + 2) / 153;
    D = (int)(doy - (153 * mp + 2) / 5 + 1);
    Mo = mp < 10 ? (int)mp + 3 : (int)mp - 9;
    Y = (int)(y + (Mo <= 2));
}

static const char* WD_NAMES[] = {"日", "一", "二", "三", "四", "五", "六"};

// ================= BLE =================
class RxCallbacks : public NimBLECharacteristicCallbacks {
    void onWrite(NimBLECharacteristic* c, NimBLEConnInfo& connInfo) override {
        std::string v = c->getValue();
        rxBuf = "";
        for (size_t i = 0; i < v.size(); i++) rxBuf += (char)v[i];
        rxPending = true;   // 回调里只搬数据，解析放 loop（回调上下文不宜重活）
    }
};

static void bleNotify(const String& s) {
    if (txChar && bleConnected) {
        txChar->setValue((uint8_t*)s.c_str(), s.length());
        txChar->notify();
    }
}

static void setupBle() {
    NimBLEDevice::init("CoreS3-Dock");
    NimBLEDevice::setMTU(185);       // 中文通知超 20 字节，需大 MTU（手机侧 BtApi 连接时已协商 185）
    NimBLEDevice::setPower(ESP_PWR_LVL_P9);
    NimBLEServer* server = NimBLEDevice::createServer();
    NimBLEService* svc = server->createService(SVC_UUID);
    NimBLECharacteristic* rx = svc->createCharacteristic(RX_UUID, NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR);
    rx->setCallbacks(new RxCallbacks());
    txChar = svc->createCharacteristic(TX_UUID, NIMBLE_PROPERTY::NOTIFY);
    svc->start();
    NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
    adv->addServiceUUID(SVC_UUID);
    adv->setName("CoreS3-Dock");
    adv->start();
}

/** 处理一条手机指令行（T|epoch / N|title|body / D 清空通知；# 开头走分包重组） */
static void handleRx(const String& line) {
    // 分包帧：#<idx>/<total>|<片段>，按序收齐后重组递归处理；乱序/超时丢弃
    if (line.startsWith("#")) {
        int slash = line.indexOf('/');
        int bar = line.indexOf('|', slash);
        if (slash < 2 || bar < 0) return;
        int idx = line.substring(1, slash).toInt();
        int total = line.substring(slash + 1, bar).toInt();
        if (total <= 0 || total > 20) return;
        String part = line.substring(bar + 1);
        if (idx == 0) {
            reasmBuf = part; reasmNext = 1; reasmTotal = total; reasmDeadline = millis() + 3000;
        } else if (reasmTotal == total && idx == reasmNext) {
            reasmBuf += part; reasmNext++; reasmDeadline = millis() + 3000;
        } else {
            reasmTotal = 0; reasmBuf = ""; reasmNext = 0;
            return;
        }
        if (reasmNext >= reasmTotal) {
            String full = reasmBuf;
            reasmTotal = 0; reasmBuf = ""; reasmNext = 0;
            handleRx(full);
        }
        return;
    }
    if (line == "D") {                 // 清空全部通知（手机侧主动消除）
        noticeCount = 0;
        popupActive = false;
        return;
    }
    if (line.startsWith("T|")) {
        uint32_t epoch = (uint32_t)line.substring(2).toInt();
        if (epoch > 1700000000UL) {
            int Y, Mo, D, h, mi, s, wd;
            epochToLocal(epoch, Y, Mo, D, h, mi, s, wd);
            m5::rtc_datetime_t dt;
            dt.date.year = Y; dt.date.month = Mo; dt.date.date = D;
            dt.time.hours = h; dt.time.minutes = mi; dt.time.seconds = s;
            dt.date.weekDay = wd;
            M5.Rtc.setDateTime(dt);
            timeSynced = true;
            petMood = MOOD_HAPPY; moodUntil = millis() + 2000;
        }
        return;
    }
    if (line.startsWith("N|")) {
        int p1 = line.indexOf('|', 2);
        String title = p1 < 0 ? line.substring(2) : line.substring(2, p1);
        String body  = p1 < 0 ? "" : line.substring(p1 + 1);
        pushNotice(title, body);
        popupActive = true; popupStart = millis(); popupUntil = millis() + 4000;
        petMood = MOOD_NOTIFY; moodUntil = millis() + 4000;
        return;
    }
}

static void pushNotice(const String& title, const String& body) {
    for (int i = 2; i > 0; i--) notices[i] = notices[i - 1];
    notices[0].title = title;
    notices[0].body = body;
    if (timeSynced) {
        m5::rtc_datetime_t dt = M5.Rtc.getDateTime();
        notices[0].hh = dt.time.hours; notices[0].mm = dt.time.minutes;
    } else {
        notices[0].hh = 99; notices[0].mm = 99;
    }
    if (noticeCount < 3) noticeCount++;
}

// ================= 页面绘制 =================
static void drawStatusBar() {
    spr->fillRect(0, 0, 320, 24, C_BG);
    // 页点
    for (int i = 0; i < PAGE_COUNT; i++) {
        uint32_t c = (i == page) ? C_BRAND_A : C_SURFACE2;
        spr->fillCircle(14 + i * 14, 12, i == page ? 4 : 3, c);
    }
    // BLE 状态点
    spr->fillCircle(268, 12, 4, bleConnected ? C_GREEN : C_RED);
    spr->setFont(&fonts::efontCN_14);
    spr->setTextColor(C_SUB);
    spr->setTextDatum(textdatum_t::middle_left);
    spr->drawString(bleConnected ? "已连手机" : "等待连接", 278, 12);
    // 电量
    int batt = M5.Power.getBatteryLevel();
    if (batt >= 0) {
        spr->setTextDatum(textdatum_t::middle_right);
        spr->setTextColor(C_SUB);
        spr->drawString(String(batt) + "%", 250, 12);
    }
}

static void drawClockPage() {
    m5::rtc_datetime_t dt = M5.Rtc.getDateTime();
    if (!timeSynced) {
        spr->setFont(&fonts::efontCN_24);
        spr->setTextColor(C_SUB);
        spr->setTextDatum(textdatum_t::middle_center);
        spr->drawString("等待手机对时…", 160, 110);
        spr->setFont(&fonts::efontCN_14);
        spr->drawString("手机连上蓝牙后自动同步时间", 160, 150);
        if ((millis() / 500) % 2 == 0) {
            spr->fillRoundRect(110, 180, 100, 6, 3, C_SURFACE2);
        }
        return;
    }
    // 时分大字（品牌渐变：逐列画文本做不到，退而求其次——上层字 A 色，秒 B 色点缀）
    char buf[8];
    snprintf(buf, sizeof(buf), "%02d:%02d", dt.time.hours, dt.time.minutes);
    spr->setFont(&fonts::DejaVu56);
    spr->setTextColor(C_TEXT);
    spr->setTextDatum(textdatum_t::middle_center);
    spr->drawString(buf, 160, 100);
    snprintf(buf, sizeof(buf), "%02d", dt.time.seconds);
    spr->setFont(&fonts::DejaVu24);
    spr->setTextColor(C_BRAND_A);
    spr->drawString(buf, 160, 148);
    // 日期行
    char dbuf[40];
    snprintf(dbuf, sizeof(dbuf), "%d年%d月%d日 星期%s",
             dt.date.year, dt.date.month, dt.date.date, WD_NAMES[dt.date.weekDay % 7]);
    spr->setFont(&fonts::efontCN_16);
    spr->setTextColor(C_SUB);
    spr->drawString(dbuf, 160, 185);
    // 番茄钟迷你状态
    if (pomoState == POMO_WORK || pomoState == POMO_BREAK || pomoState == POMO_PAUSED) {
        uint32_t total = (pomoState == POMO_BREAK) ? POMO_BREAK_MS : POMO_WORK_MS;
        float t = 1.0f - (float)pomoRemainMs / total;
        spr->fillRoundRect(60, 210, 200, 8, 4, C_SURFACE2);
        spr->fillGradientRect(60, 210, (int)(200 * t), 8, C_BRAND_A, C_BRAND_B, lgfx::v1::HLINEAR);
    }
}

/** 画宠物小P（2x 超采样绘制到 petSpr，外部 pushRotateZoomWithAA 缩小上屏防锯齿）。
 *  小P 设计：超椭圆渐变身体 + 肚子高光区 + 大双高光眼睛 + ω 猫嘴 + 腮红 + 发光天线球。
 *  petSpr 画布 240x240，宠物中心 (120,118)，地面线 y=212。hop=跳跃偏移像素(2x)，breath=呼吸相位[0,1)。
 */
static void drawPet(uint32_t now, float hop, float breathT) {
    static const int CX = 120, CY = 118, GY = 212;
    int R = 84 + (int)(sinf(breathT * 6.28318f) * 2.0f);   // 呼吸微缩放
    int cy = CY - (int)(hop * 2.0f);
    petSpr->fillSprite(C_BG);

    // 影子（跳起时缩小变淡）
    int sw = (int)(R * 1.15f * (1.0f - hop / 50.0f));
    petSpr->fillEllipse(CX, GY + 8, sw, 12, 0x0A0B10);

    // 身体：超椭圆（squircle，n=4）逐扫描线垂直三段渐变 + 横向边缘压暗（伪体积光）
    for (int dy = -R; dy <= R; dy++) {
        float ny = (float)dy / R;
        float t = (ny + 1.0f) * 0.5f;
        uint32_t c = (t < 0.45f)
            ? lerpColor(0xAEBFFF, C_BRAND_A, t / 0.45f)
            : lerpColor(C_BRAND_A, C_BRAND_B, (t - 0.45f) / 0.55f);
        float w = R * powf(fmaxf(0.0f, 1.0f - powf(fabsf(ny), 4.0f)), 0.25f);
        if (w < 1) continue;
        petSpr->drawGradientHLine(CX - (int)w, cy + dy, (int)(w * 2), c, lerpColor(c, 0x3D4A99, 0.30f));
    }
    // 肚子：浅色椭圆区（与体色混合，柔和）
    petSpr->fillEllipse(CX, cy + (int)(R * 0.52f), (int)(R * 0.58f), (int)(R * 0.40f),
                        lerpColor(0x8CA0FF, 0xF5F6FF, 0.55f));

    // 天线：茎 + 脉动发光球
    int ax = CX, ay = cy - R + 2;
    petSpr->fillRect(ax - 3, ay - 24, 6, 26, lerpColor(C_BRAND_B, 0xFFFFFF, 0.15f));
    float pulse = 0.5f + 0.5f * sinf(now / 400.0f);
    petSpr->fillCircle(ax, ay - 32, 13, lerpColor(0xC77DFF, C_PINK, pulse * 0.4f));
    petSpr->fillCircle(ax, ay - 32, 8, lerpColor(0xE0B0FF, 0xFFFFFF, pulse * 0.5f));

    bool happy = (petMood == MOOD_HAPPY || petMood == MOOD_NOTIFY) && now < moodUntil;
    bool notify = (petMood == MOOD_NOTIFY) && now < moodUntil;
    int ex = (int)(R * 0.40f), eyeY = cy + (int)(R * 0.02f);
    int eyeW = (int)(R * 0.155f), eyeH = (int)(R * 0.21f);
    if (happy) {
        // ‿ ‿ 开心闭眼（下弯弧线，加粗）
        petSpr->drawArc(CX - ex, eyeY, eyeW - 2, eyeW + 2, 20, 160, 0x1B1D2E);
        petSpr->drawArc(CX + ex, eyeY, eyeW - 2, eyeW + 2, 20, 160, 0x1B1D2E);
    } else if (blinking) {
        petSpr->drawArc(CX - ex, eyeY, eyeW - 2, eyeW + 2, 20, 160, 0x1B1D2E);
        petSpr->drawArc(CX + ex, eyeY, eyeW - 2, eyeW + 2, 20, 160, 0x1B1D2E);
    } else {
        // 大眼：深藏青底 + 主高光 + 副高光
        petSpr->fillEllipse(CX - ex, eyeY, eyeW, eyeH, 0x1B1D2E);
        petSpr->fillEllipse(CX + ex, eyeY, eyeW, eyeH, 0x1B1D2E);
        petSpr->fillCircle(CX - ex - eyeW / 3, eyeY - eyeH / 3, eyeW / 2, 0xFFFFFF);
        petSpr->fillCircle(CX + ex - eyeW / 3, eyeY - eyeH / 3, eyeW / 2, 0xFFFFFF);
        petSpr->fillCircle(CX - ex + eyeW / 3, eyeY + eyeH / 3, eyeW / 5, lerpColor(0xFFFFFF, C_BRAND_A, 0.3f));
        petSpr->fillCircle(CX + ex + eyeW / 3, eyeY + eyeH / 3, eyeW / 5, lerpColor(0xFFFFFF, C_BRAND_A, 0.3f));
    }
    // 腮红（体色向粉色混合，不扎眼）
    uint32_t blush = lerpColor(0x8CA0FF, C_PINK, 0.55f);
    petSpr->fillEllipse(CX - (int)(R * 0.58f), cy + (int)(R * 0.30f), (int)(R * 0.15f), (int)(R * 0.09f), blush);
    petSpr->fillEllipse(CX + (int)(R * 0.58f), cy + (int)(R * 0.30f), (int)(R * 0.15f), (int)(R * 0.09f), blush);
    // 嘴：ω 猫嘴（两个上弯小弧）；通知时变 O 嘴
    int my = cy + (int)(R * 0.30f);
    if (notify) {
        petSpr->fillCircle(CX, my + 4, 10, 0x1B1D2E);
        petSpr->fillEllipse(CX, my + 8, 5, 3, lerpColor(C_PINK, 0xFFFFFF, 0.2f));
    } else {
        petSpr->drawArc(CX - 11, my, 8, 11, 200, 340, 0x1B1D2E);
        petSpr->drawArc(CX + 11, my, 8, 11, 200, 340, 0x1B1D2E);
    }
    // 通知兴奋：飘爱心（上升淡出）
    if (notify) {
        float t = (now % 1100) / 1100.0f;
        int hy = cy - R - 44 - (int)(t * 30);
        uint32_t hc = lerpColor(C_PINK, C_RED, t);
        int hx = CX + R - 20;
        petSpr->fillCircle(hx - 7, hy, 8, hc);
        petSpr->fillCircle(hx + 7, hy, 8, hc);
        petSpr->fillTriangle(hx - 13, hy + 5, hx + 13, hy + 5, hx, hy + 20, hc);
    }
    // 脚：两个深色小椭圆
    petSpr->fillEllipse(CX - (int)(R * 0.36f), GY - 2, 18, 9, lerpColor(C_BRAND_B, 0x1B1D2E, 0.35f));
    petSpr->fillEllipse(CX + (int)(R * 0.36f), GY - 2, 18, 9, lerpColor(C_BRAND_B, 0x1B1D2E, 0.35f));
}

static void drawPetPage(uint32_t now) {
    float hop = 0;
    if (hopping) {
        float t = (now - hopStart) / 350.0f;
        if (t >= 1.0f) hopping = false;
        else hop = sinf(t * 3.14159f) * 22;
    }
    drawPet(now, hop, (now % 2400) / 2400.0f);
    // 2x 超采样 → AA 缩小上屏（petSpr 中心落在屏幕 (160,146)：地面线 212→192）
    petSpr->pushRotateZoomWithAA(160, 146, 0, 0.5f, 0.5f, 0x010101);
    spr->setFont(&fonts::efontCN_24);
    spr->setTextColor(C_TEXT);
    spr->setTextDatum(textdatum_t::middle_center);
    spr->drawString("小P", 160, 218);
    spr->setFont(&fonts::efontCN_14);
    spr->setTextColor(C_SUB);
    spr->drawString("摸摸我", 232, 218);
}

static void drawPomoPage() {
    const char* label = "未开始";
    uint32_t ringColor = C_SUB;
    uint32_t total = POMO_WORK_MS;
    if (pomoState == POMO_WORK)  { label = "专注中"; ringColor = C_BRAND_A; }
    if (pomoState == POMO_BREAK) { label = "休息中"; ringColor = C_GREEN; total = POMO_BREAK_MS; }
    if (pomoState == POMO_PAUSED){ label = "已暂停"; ringColor = C_SUB; }
    float t = (pomoState == POMO_IDLE) ? 0 : 1.0f - (float)pomoRemainMs / total;
    // 进度环
    spr->drawArc(160, 105, 78, 88, 0, 360, C_SURFACE2);
    if (t > 0) spr->drawArc(160, 105, 78, 88, -90, -90 + 360.0f * t, ringColor);
    // 中央时间
    uint32_t sec = pomoRemainMs / 1000;
    char buf[8];
    snprintf(buf, sizeof(buf), "%02d:%02d", (int)(sec / 60), (int)(sec % 60));
    spr->setFont(&fonts::DejaVu40);
    spr->setTextColor(C_TEXT);
    spr->setTextDatum(textdatum_t::middle_center);
    spr->drawString(buf, 160, 95);
    spr->setFont(&fonts::efontCN_16);
    spr->setTextColor(ringColor);
    spr->drawString(label, 160, 140);
    if (pomoRound > 0) {
        char rbuf[16];
        snprintf(rbuf, sizeof(rbuf), "已完成 %d 轮", pomoRound);
        spr->setTextColor(C_SUB);
        spr->drawString(rbuf, 160, 62);
    }
    // 按钮
    bool running = (pomoState == POMO_WORK || pomoState == POMO_BREAK);
    spr->fillGradientRect(30, 195, 120, 36, C_BRAND_A, C_BRAND_B, lgfx::v1::HLINEAR);
    spr->setFont(&fonts::efontCN_16);
    spr->setTextColor(0xFFFFFF);
    spr->drawString(running ? "暂停" : (pomoState == POMO_PAUSED ? "继续" : "开始"), 90, 213);
    spr->fillRoundRect(170, 195, 120, 36, 18, C_SURFACE2);
    spr->setTextColor(C_SUB);
    spr->drawString("重置", 230, 213);
}

static void drawNoticePage() {
    spr->setFont(&fonts::efontCN_16);
    spr->setTextColor(C_SUB);
    spr->setTextDatum(textdatum_t::top_left);
    if (noticeCount == 0) {
        spr->setTextDatum(textdatum_t::middle_center);
        spr->drawString("暂无通知", 160, 60);
        spr->setFont(&fonts::efontCN_14);
        spr->drawString("手机连上蓝牙后，微信消息会推到这里", 160, 100);
        return;
    }
    // 顶部操作提示
    spr->setFont(&fonts::efontCN_14);
    spr->setTextColor(C_SUB);
    spr->setTextDatum(textdatum_t::top_right);
    spr->drawString("点按卡片删除", 308, 30);
    for (int i = 0; i < noticeCount; i++) {
        int y = 48 + i * 64;
        spr->fillRoundRect(12, y, 296, 56, 10, C_SURFACE);
        spr->fillCircle(28, y + 17, 5, C_BRAND_A);
        spr->setTextDatum(textdatum_t::top_left);
        spr->setTextColor(C_TEXT);
        spr->setFont(&fonts::efontCN_16);
        String title = notices[i].title;
        if (title.length() > 30) title = title.substring(0, 30);
        spr->drawString(title, 42, y + 7);
        // 时间
        if (notices[i].hh != 99) {
            char tbuf[8];
            snprintf(tbuf, sizeof(tbuf), "%02d:%02d", notices[i].hh, notices[i].mm);
            spr->setTextDatum(textdatum_t::top_right);
            spr->setTextColor(C_SUB);
            spr->drawString(tbuf, 300, y + 9);
        }
        spr->setTextDatum(textdatum_t::top_left);
        spr->setTextColor(C_SUB);
        spr->setFont(&fonts::efontCN_14);
        String body = notices[i].body;
        if (body.length() > 36) body = body.substring(0, 36);
        spr->drawString(body, 42, y + 30);
    }
}

/** 新通知浮层（任意页面顶部滑出） */
static void drawPopup(uint32_t now) {
    if (!popupActive) return;
    if (now > popupUntil) { popupActive = false; return; }
    float t = (now - popupStart) / 250.0f;
    if (t > 1) t = 1;
    int y = -70 + (int)(t * 82);     // 滑入
    spr->fillRoundRect(16, y, 288, 62, 12, C_SURFACE2);
    spr->fillRoundRect(16, y, 4, 62, 2, C_BRAND_A);
    spr->setTextDatum(textdatum_t::top_left);
    spr->setFont(&fonts::efontCN_16);
    spr->setTextColor(C_TEXT);
    String title = notices[0].title;
    if (title.length() > 28) title = title.substring(0, 28);
    spr->drawString(title, 30, y + 8);
    spr->setFont(&fonts::efontCN_14);
    spr->setTextColor(C_SUB);
    String body = notices[0].body;
    if (body.length() > 34) body = body.substring(0, 34);
    spr->drawString(body, 30, y + 34);
}

// ================= 逻辑推进 =================
static void tickPomo(uint32_t now) {
    if (pomoState != POMO_WORK && pomoState != POMO_BREAK) { pomoLastTick = now; return; }
    uint32_t dt = now - pomoLastTick;
    pomoLastTick = now;
    if (dt >= pomoRemainMs) {
        // 阶段结束
        flashUntil = now + 2400;
        if (pomoState == POMO_WORK) {
            pomoRound++;
            pomoState = POMO_BREAK; pomoRemainMs = POMO_BREAK_MS;
            bleNotify("P|WORK_DONE");
            petMood = MOOD_HAPPY; moodUntil = now + 4000;
        } else {
            pomoState = POMO_WORK; pomoRemainMs = POMO_WORK_MS;
            bleNotify("P|BREAK_DONE");
            petMood = MOOD_FOCUS; moodUntil = now + 4000;
        }
    } else {
        pomoRemainMs -= dt;
    }
}

static void tickPet(uint32_t now) {
    if (now >= nextBlinkAt) { blinking = true; blinkStart = now; nextBlinkAt = now + 2200 + (now % 1800); }
    if (blinking && now - blinkStart > 160) blinking = false;
    if (!hopping && now >= nextHopAt) { hopping = true; hopStart = now; nextHopAt = now + 3000 + (now % 2600); }
    if (now >= moodUntil && petMood != MOOD_IDLE) {
        petMood = (pomoState == POMO_WORK) ? MOOD_FOCUS : MOOD_IDLE;
    }
}

static void onTap(int x, int y) {
    if (page == 2) {
        // 番茄按钮区
        if (y >= 195 && y <= 231) {
            if (x >= 30 && x <= 150) {
                if (pomoState == POMO_WORK || pomoState == POMO_BREAK) {
                    pomoState = POMO_PAUSED;
                    bleNotify("P|STOP");
                } else {
                    if (pomoState == POMO_IDLE) { pomoRemainMs = POMO_WORK_MS; }
                    pomoState = (pomoState == POMO_PAUSED) ? POMO_WORK : POMO_WORK;
                    pomoLastTick = millis();
                    bleNotify("P|START");
                    petMood = MOOD_FOCUS; moodUntil = millis() + 1500;
                }
            } else if (x >= 170 && x <= 290) {
                pomoState = POMO_IDLE; pomoRemainMs = POMO_WORK_MS; pomoRound = 0;
                bleNotify("P|STOP");
            }
        }
    } else if (page == 1) {
        // 摸头互动：点在宠物身体区域（屏幕中心 160,145 附近）
        int dx = x - 160, dy = y - 145;
        if (dx * dx + dy * dy < 65 * 65) {
            petMood = MOOD_HAPPY; moodUntil = millis() + 2000;
            hopping = true; hopStart = millis();
        }
    } else if (page == 3) {
        // 通知页：点按卡片删除该条（卡片 y=48+i*64，高 56）
        if (y >= 48) {
            int idx = (y - 48) / 64;
            int within = (y - 48) % 64;
            if (idx >= 0 && idx < noticeCount && within < 56) {
                for (int i = idx; i < noticeCount - 1; i++) notices[i] = notices[i + 1];
                noticeCount--;
            }
        }
    }
}

// ================= 主流程 =================
void setup() {
    M5.begin();
    M5.Display.setBrightness(180);
    M5.Display.setColorDepth(16);
    spr = new LGFX_Sprite(&M5.Display);
    spr->setColorDepth(16);
    spr->setPsram(true);
    spr->createSprite(320, 240);
    petSpr = new LGFX_Sprite(&M5.Display);
    petSpr->setColorDepth(16);
    petSpr->setPsram(true);
    petSpr->createSprite(240, 240);   // 宠物 2x 超采样画布
    setupBle();
    nextBlinkAt = millis() + 2000;
    nextHopAt = millis() + 4000;
    pomoLastTick = millis();
}

void loop() {
    M5.update();
    uint32_t now = millis();

    // BLE 连接状态跟踪（断线自动恢复广播）
    bool conn = NimBLEDevice::getServer()->getConnectedCount() > 0;
    if (conn && !bleConnected) {
        bleConnected = true;
        bleNotify("RQ|T");           // 连上就要时间
    } else if (!conn && bleConnected) {
        bleConnected = false;
    }
    if (!bleConnected && !NimBLEDevice::getAdvertising()->isAdvertising()) {
        NimBLEDevice::getAdvertising()->start();
    }

    // 手机指令
    if (rxPending) {
        rxPending = false;
        String line = rxBuf;
        rxBuf = "";
        handleRx(line);
    }

    // 触摸：按下记起点，松开判滑动/点按
    static int touchX0 = 0, touchY0 = 0;
    static bool touching = false;
    auto t = M5.Touch.getDetail();
    if (t.wasPressed()) { touchX0 = t.x; touchY0 = t.y; touching = true; }
    if (touching && t.wasReleased()) {
        touching = false;
        int dx = t.x - touchX0;
        if (dx <= -60) page = (page + 1) % PAGE_COUNT;
        else if (dx >= 60) page = (page + PAGE_COUNT - 1) % PAGE_COUNT;
        else onTap(t.x, t.y);
    }

    tickPomo(now);
    tickPet(now);
    // 分包重组超时丢弃（残帧不悬挂）
    if (reasmTotal > 0 && now > reasmDeadline) {
        reasmTotal = 0; reasmBuf = ""; reasmNext = 0;
    }

    // ===== 绘制 =====
    spr->fillSprite(C_BG);
    drawStatusBar();
    switch (page) {
        case 0: drawClockPage(); break;
        case 1: drawPetPage(now); break;
        case 2: drawPomoPage(); break;
        case 3: drawNoticePage(); break;
    }
    // 完成闪屏提醒（静音场景的视觉闹钟）
    if (now < flashUntil) {
        if ((now / 300) % 2 == 0) spr->fillRect(0, 0, 320, 240, lerpColor(C_BRAND_A, C_BRAND_B, (now % 600) / 600.0f));
    }
    drawPopup(now);
    spr->pushSprite(0, 0);
    delay(66);                        // ~15fps
}
