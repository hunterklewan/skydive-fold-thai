package com.skydive.fold.core.shizuku;

import android.os.ParcelFileDescriptor;

interface ISkydiveShellService {
    // Mandatory Shizuku UserService teardown transaction code
    void destroy() = 16777114;

    String ping() = 1;
    ParcelFileDescriptor captureScreenPngPipe() = 2;
    boolean injectTap(int x, int y) = 3;
    boolean injectSwipe(int x1, int y1, int x2, int y2, int durationMs) = 4;
    boolean injectKeyEvent(int keyCode) = 5;
    boolean injectKeyCombination(int metaKeyCode, int keyCode) = 6;
    boolean injectAsciiText(String text) = 7;
    String runAllowedCommand(in String[] args, int timeoutMs) = 8;

    // Grants this app's own runtime/special permissions and enables its accessibility service.
    // Fixed package/commands only; no caller-supplied package or arbitrary shell execution.
    String grantAllOwnPermissions() = 9;
}
