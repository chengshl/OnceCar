// Shizuku UserService 接口：跑在常驻 shell 进程中，以毫秒级延迟注入触摸与按键事件。
// 相比每次 spawn `input` 命令（约 200-400ms），injectInputEvent 直连系统服务。
package io.github.shaonialife.cardeck.shizuku;

import android.os.ParcelFileDescriptor;
import android.view.Surface;

interface ICarInput {
    boolean tap(int displayId, int x, int y);
    boolean swipe(int displayId, int startX, int startY, int endX, int endY, int durationMs);

    // 连续多指触摸原语（v3 per-slot 化）：slot 首参，每个槽位各自独立的会话，
    // 支持单指拖拽（ASYNC 模式防滞后 + 流断自愈）与双指聚合缩放（buildMulti）。
    boolean pointerDown(int slot, int displayId, int x, int y);
    boolean pointerMove(int slot, int displayId, int x, int y);
    boolean pointerUp(int slot, int displayId, int x, int y);

    // 按键注入（车机旋钮 / 四向方向键 / 确认 / 返回）：与触摸同一条 injectInputEvent 通路，
    // KeyEvent 带 targetDisplayId 直注虚拟屏，毫秒级、不碰手机主屏。
    boolean keyEvent(int displayId, int keyCode);

    // 受信虚拟屏（shell 权限）：第三方应用的新任务可落在其上，
    // 解决「应用内跳转的任务被重定向到手机主屏」问题（AOSP 安全策略）。
    // trusted=false：不声明 FLAG_TRUSTED——第三方任务无法被系统安置到该屏
    // （dock 屏只承载自有 DockActivity，去掉受信可杜绝其它应用任务逃逸上来）。
    int createDisplay(String name, int width, int height, int dpi, in Surface surface, boolean trusted);
    boolean releaseDisplay(int displayId);

    // 动态调整虚拟屏尺寸（创建者才可调）：屏上应用的配置变更由系统派发，
    // 应用自行 relayout——地图屏「分屏 ⇄ 全屏」切换即用此能力（任务不动，状态不丢）。
    boolean resizeDisplay(int displayId, int width, int height, int dpi);

    boolean ping();
    String diag();

    // 服务进程 PID：应用侧清理「非当前绑定进程」的陈旧 UserService 时用于排除自己
    // （旧进程持有的虚拟屏跨进程无法 release，杀进程是唯一释放途径，见 CarInputClient）。
    int pid();

    // Shell 侧 REMOTE_SUBMIX 音频采集：通过只读管道将 16bit 小端 PCM 实时流回主进程。
    // 管道断裂或客户端退出时 shell 侧自动停止并释放 AudioRecord，避免残留静音。
    ParcelFileDescriptor startAudioCapture(int sampleRate, int channelCount, int frameBytes);
    void stopAudioCapture();
    String audioCaptureDiag();
}
