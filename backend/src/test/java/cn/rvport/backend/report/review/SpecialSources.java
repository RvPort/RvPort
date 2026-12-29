package cn.rvport.backend.report.review;

import java.nio.charset.Charset;
import java.util.List;

/** 离线样本仅复用故障路径，不声称远端文件采用这些具体编码。 */
record SpecialSources(String path, byte[] bytes, boolean text) {
    static List<SpecialSources> fixtures() {
        return List.of(
            new SpecialSources("greenffts/tests/TimingCode/fftTiming.c",
                "/* 计时 */\r\nint fft;\r\n".getBytes(Charset.forName("GB18030")), true),
            new SpecialSources("tests/relacy/relacy/relacy/stdlib/windows.hpp",
                "// café\n#pragma once\n".getBytes(Charset.forName("windows-1252")), true),
            new SpecialSources("tests/data/goldenSamples/dictID.bin", new byte[]{-1,0,2,9,22,44}, false),
            new SpecialSources("test/divlu_fuzz_inputs/seed0", new byte[]{0,0,0,0,1,0,0,0}, false));
    }
}
