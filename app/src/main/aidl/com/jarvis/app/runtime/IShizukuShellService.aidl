package com.jarvis.app.runtime;

interface IShizukuShellService {
    void destroy() = 16777114;
    int getUid() = 1;
    String execCommand(String command, long timeoutMs) = 2;
    byte[] execBinary(String command, long timeoutMs) = 3;
}
