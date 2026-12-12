package com.fire17.assistlaunch;

// Runs inside a Shizuku UserService, i.e. as the shell uid (2000) when Shizuku runs via adb.
interface IShellService {
    // Reserved by Shizuku for UserService teardown.
    void destroy() = 16777114;

    // Runs argv (no shell interpretation). Returns "<exitCode>\n<combined stdout+stderr>".
    String exec(in String[] argv) = 1;
}
