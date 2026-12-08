package com.yyh.aiphone.shizuku;

interface IShizukuUserService {
    void destroy() = 16777114; // Shizuku reserved transaction id.
    String exec(String command) = 1;
    byte[] screenshotJpeg(int maxWidth, int quality) = 2;
}
