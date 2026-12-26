// MIT License

// Copyright (c) 2019-2021 bloc97
// All rights reserved.

// Permission is hereby granted, free of charge, to any person obtaining a copy
// of this software and associated documentation files (the "Software"), to deal
// in the Software without restriction, including without limitation the rights
// to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
// copies of the Software, and to permit persons to whom the Software is
// furnished to do so, subject to the following conditions:

// The above copyright notice and this permission notice shall be included in all
// copies or substantial portions of the Software.

// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
// IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
// FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
// AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
// LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
// OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
// SOFTWARE.

// Lumia Mali: small student networks for Mali-class GPUs, distilled from Anime4K by bloc97
// (https://github.com/bloc97/Anime4K, MIT licence above): Restore CNN (S), initialised from Lumia Lite 3x3.
// Weights trained for Lumia Player on CC-BY images (Big Buck Bunny / Tears of Steel (c) Blender
// Foundation, Pepper&Carrot by David Revoy) with the Anime4K teacher's output as the target.
// Distributed under the same MIT licence.
// Lumia Mali 60 v2 (Restore): 2 passes, <= 9 taps per pass, mediump vec4/mat4: 3x3 conv 3->4 | CReLU, 5-tap cross conv 8->4, CReLU, 1x1 8->1 grey + RGB bias, residual. Cost model (v0.9 refit): ~12.5 ms at 1280x720 on Mali-G57 MP1 (bench), for 50/60 fps sources.

//!DESC Anime4K-Mali60v2-Restore-(Lumia)-Conv-4x3x3x3
//!HOOK MAIN
//!BIND MAIN
//!SAVE mali60v2_c1
//!WIDTH MAIN.w
//!HEIGHT MAIN.h
//!COMPONENTS 4
#define go_0(x_off, y_off) (MAIN_texOff(vec2(x_off, y_off)))
vec4 hook() {
    vec4 result = mat3x4(-0.25363898, 0.060231056, 0.092525229, -0.13518456, -0.11913958, 0.17644823, 0.28517973, -0.13607097, -0.13933375, 0.17549747, 0.16730927, -0.1321981) * go_0(-1.0, -1.0).rgb;
    result += mat3x4(-0.16168171, -0.062689193, 0.20581117, 0.29995933, -0.076301076, -0.31708851, 0.26014924, 0.36003238, -0.069818273, -0.064682245, 0.1494513, 0.3643848) * go_0(-1.0, 0.0).rgb;
    result += mat3x4(0.012125974, -0.44419804, -0.037599251, 0.20459539, 0.077404447, -0.40331313, -0.05122802, 0.077409416, 0.012024751, -0.32089165, 0.040350512, -0.004919115) * go_0(-1.0, 1.0).rgb;
    result += mat3x4(-0.07034523, 0.3194457, 0.1054013, -0.17952582, -0.27626163, 0.12405452, 0.1126607, -0.13329275, -0.28455019, 0.051172182, 0.12446347, -0.1615106) * go_0(0.0, -1.0).rgb;
    result += mat3x4(-0.14146282, 0.11907659, 0.00010000621, 0.24205349, -0.29540217, -0.0011604112, -0.15368356, 0.36275214, -0.21960396, 0.017627668, -0.27230972, 0.13417846) * go_0(0.0, 0.0).rgb;
    result += mat3x4(0.11201695, -0.1004713, -0.37976706, -0.088116281, 0.16298391, 0.00099162629, -0.49390975, 0.14526217, 0.20902859, -0.10403905, -0.21275838, -0.026536155) * go_0(0.0, 1.0).rgb;
    result += mat3x4(0.077537738, 0.1500922, -0.16588187, -0.13917501, -0.070165098, 0.17350839, -0.059827618, -0.20275986, 0.26623827, 0.20878272, 0.0099988291, -0.12572202) * go_0(1.0, -1.0).rgb;
    result += mat3x4(0.15463631, 0.046253677, 0.18641651, -0.29263377, 0.34941, 0.1230084, 0.18458229, -0.34384483, 0.2242851, 0.093878418, -0.068530254, -0.054092944) * go_0(1.0, 0.0).rgb;
    result += mat3x4(0.25440481, 0.21474688, -0.22877376, 0.090756312, 0.21844557, 0.31856576, -0.25765297, -0.16463041, 0.018996844, 0.10802265, -0.013100382, 0.0097371945) * go_0(1.0, 1.0).rgb;
    result += vec4(0.033129383, -0.3458876, 0.20215125, 0.077323474);
    return result;
}
//!DESC Anime4K-Mali60v2-Restore-(Lumia)-Cross-4x5x8-Grey
//!HOOK MAIN
//!BIND MAIN
//!BIND mali60v2_c1
//!SAVE MAIN
//!WIDTH mali60v2_c1.w
//!HEIGHT mali60v2_c1.h
vec4 hook() {
    vec4 t0 = mali60v2_c1_texOff(vec2(0.0, 0.0));
    vec4 h = mat4(0.14078669, -0.028052399, 0.29381192, -0.2090262, -0.0307771, 0.024965854, 0.083187222, -0.095966123, -0.091639481, 0.13379313, 0.041638184, -0.086965166, 0.038726497, 0.011622176, -0.23367828, 0.07915286) * max(t0, 0.0) + mat4(-0.0035954991, 0.071814932, 0.10141396, 0.054974824, 0.052592378, -0.023711655, -0.031749804, -0.0047563468, 0.14212245, 0.0035682919, 0.072981343, 0.047052167, 0.061308883, 0.048797928, 0.32487708, -0.25486326) * max(-t0, 0.0);
    vec4 t1 = mali60v2_c1_texOff(vec2(-1.0, 0.0));
    h += mat4(0.12709504, 0.010197489, -0.089208789, 0.0027127676, -0.12240344, 0.15072922, 0.16748391, -0.0011662903, -0.27953121, -0.049709722, -0.28730866, 0.38439062, -0.24329469, -0.10266489, 0.059888829, -0.14431158) * max(t1, 0.0) + mat4(0.10521876, -0.37790981, -0.22655837, -0.2220348, -0.04326874, 0.034227662, -0.16074114, 0.14744446, 0.039595585, 0.2741749, 0.22462045, -0.24385619, 0.18910855, -0.09216892, -0.083384357, -0.18718524) * max(-t1, 0.0);
    vec4 t2 = mali60v2_c1_texOff(vec2(1.0, 0.0));
    h += mat4(-0.088993043, -0.20608047, -0.21865991, 0.1492313, -0.16616365, 0.038039494, -0.17184696, -0.018113116, 0.21768796, -0.17672184, -0.13613497, 0.045969937, 0.086746544, 0.13833098, -0.14327985, 0.13441749) * max(t2, 0.0) + mat4(0.026559414, 0.1119621, 0.21606229, -0.23375598, 0.084373444, -0.087222263, 0.16720288, -0.095124893, 0.2331038, -0.170956, 0.093935855, -0.075847745, -0.61482668, 0.27848551, -0.32911545, -0.048326481) * max(-t2, 0.0);
    vec4 t3 = mali60v2_c1_texOff(vec2(0.0, -1.0));
    h += mat4(0.22069368, 0.011626112, -0.019772185, -0.037907191, 0.13365993, -0.12005276, -0.10124708, 0.075315788, -0.33688033, 0.28518796, 0.11275284, 0.043922912, 0.22920619, 0.076040678, 0.19376406, -0.048558053) * max(t3, 0.0) + mat4(0.34948835, -0.30015138, -0.17473662, 0.091907568, 0.16537982, 0.019157734, 0.10258567, -0.078739755, 0.026962576, 0.1847209, -0.062095519, 0.15652449, 0.3826786, 0.15092787, -0.1937432, 0.3413651) * max(-t3, 0.0);
    vec4 t4 = mali60v2_c1_texOff(vec2(0.0, 1.0));
    h += mat4(-0.22390543, -0.1660969, -0.030360732, 0.038423989, -0.011746952, 0.044863429, 0.013024579, 0.019650398, 0.033710524, -0.12265009, 0.15794042, -0.12724742, -0.011386718, -0.22570935, -0.055241521, -0.06095282) * max(t4, 0.0) + mat4(0.049351636, 0.20847805, 0.062041041, -0.054338273, -0.14273538, -0.033541732, -0.03924625, 0.16852637, -0.12462174, -0.23122923, -0.21879558, 0.070290036, 0.25034755, -0.33200881, 0.16739832, -0.16255105) * max(-t4, 0.0);
    h += vec4(-0.067816846, 0.054548118, -0.022958599, 0.01907431);
    float r = dot(vec4(0.13165101, -0.11642729, -0.10528469, -0.0381492), max(h, 0.0)) + dot(vec4(0.077101678, -0.21105565, -0.26671797, 0.30137581), max(-h, 0.0)) + 0.0074183382;
    vec3 result = vec3(r) + vec3(0.0026878421, 0.0032287005, 0.0024821225);
    return vec4(result + MAIN_tex(MAIN_pos).rgb, 1.0);
}
