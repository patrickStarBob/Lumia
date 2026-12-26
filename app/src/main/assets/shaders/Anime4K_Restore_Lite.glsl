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

// Lumia Lite: a small student network distilled from Anime4K-v4.0 Restore CNN (S) by bloc97
// (https://github.com/bloc97/Anime4K, MIT licence above). Weights trained for Lumia Player on
// CC-BY images (Big Buck Bunny (c) Blender Foundation, Pepper&Carrot by David Revoy), with
// Restore S's own output as the training target. Distributed under the same MIT licence.
// Lumia Lite: 2 passes, 3x3 conv 3->4, CReLU, 5x5 conv 8->1 (colourless residual, like Restore S), residual add. 308 MACs/pixel.

//!DESC Anime4K-Lite-Restore-(Lumia)-Conv-4x3x3x3
//!HOOK MAIN
//!BIND MAIN
//!SAVE lite_conv2d
//!WIDTH MAIN.w
//!HEIGHT MAIN.h
//!COMPONENTS 4
#define go_0(x_off, y_off) (MAIN_texOff(vec2(x_off, y_off)))
vec4 hook() {
    vec4 result = mat3x4(0.038227301, 0.083932251, 0.12397415, -0.036102016, 0.024916967, -0.19465235, 0.20267981, 0.043052737, -0.012878846, -0.0079746563, 0.1271368, 0.054262843) * go_0(-1.0, -1.0).rgb;
    result += mat3x4(-0.045064397, 0.15979742, 0.149537, 0.04602829, 0.15822628, -0.047484387, 0.23695025, -0.040632777, 0.058150418, 0.012635686, 0.16906181, -0.034742299) * go_0(-1.0, 0.0).rgb;
    result += mat3x4(0.25424841, 0.05810339, -0.01663027, -0.1521524, 0.12312546, 0.14406513, -0.07296133, -0.24376248, 0.054621581, -0.00030070229, -0.053401977, -0.13566068) * go_0(-1.0, 1.0).rgb;
    result += mat3x4(-0.033706423, -0.15337409, 0.073920734, 0.15514843, -0.1836126, 0.11964536, 0.24573645, 0.19872767, 0.0037444967, -0.15972115, -0.053232439, 0.12303928) * go_0(0.0, -1.0).rgb;
    result += mat3x4(-0.10614934, 0.078451872, -0.13317885, -0.069800362, 0.080348693, 0.099765033, -0.2424501, 0.16244394, 0.12610996, 0.15289097, -0.050066844, -0.12808688) * go_0(0.0, 0.0).rgb;
    result += mat3x4(0.23087183, -0.10302125, -0.17806168, -0.13373944, 0.19772135, 0.003618825, 0.0017575884, 0.012773609, 0.23073506, -0.14351748, -0.13417958, -0.11000811) * go_0(0.0, 1.0).rgb;
    result += mat3x4(-0.058170665, -0.14279078, 0.10032095, 0.18131942, -0.33370021, -0.15488145, -0.13321371, -0.065197609, -0.025590213, 0.037379283, 0.14216028, 0.13667102) * go_0(1.0, -1.0).rgb;
    result += mat3x4(-0.086451359, 0.16588786, -0.19898048, 0.17345984, -0.094809592, -0.085146025, -0.15306896, 0.13052258, -0.29494536, 0.1321809, -0.27869919, -0.0042076479) * go_0(1.0, 0.0).rgb;
    result += mat3x4(-0.18274722, -0.16433631, 0.067981519, -0.15400435, 0.0087553952, 0.030564455, -0.074915014, -0.20173457, -0.12260871, -0.039815791, 0.11276696, 0.11956765) * go_0(1.0, 1.0).rgb;
    result += vec4(0.062630489, 0.0041112457, -0.040411729, 0.041810088);
    return result;
}
//!DESC Anime4K-Lite-Restore-(Lumia)-Conv-1x5x5x8
//!HOOK MAIN
//!BIND MAIN
//!BIND lite_conv2d
//!SAVE MAIN
//!WIDTH lite_conv2d.w
//!HEIGHT lite_conv2d.h
vec4 hook() {
    float r = 0.0010094228;
    vec4 t0 = lite_conv2d_texOff(vec2(-2.0, -2.0));
    r += dot(vec4(-0.018638231, -0.0078886747, 0.012816832, -0.03876185), max(t0, 0.0));
    r += dot(vec4(-0.0059995619, -0.012807192, -0.0010231584, 0.035429031), max(-t0, 0.0));
    vec4 t1 = lite_conv2d_texOff(vec2(-2.0, -1.0));
    r += dot(vec4(-0.037973959, -0.012520934, 0.051949013, -0.025016258), max(t1, 0.0));
    r += dot(vec4(0.043767635, -0.005030124, 0.0092999293, 0.025301134), max(-t1, 0.0));
    vec4 t2 = lite_conv2d_texOff(vec2(-2.0, 0.0));
    r += dot(vec4(-0.02872825, -0.013655423, 0.017317902, -0.035290502), max(t2, 0.0));
    r += dot(vec4(-0.017489113, 0.0044728378, -0.0027558161, 0.092729077), max(-t2, 0.0));
    vec4 t3 = lite_conv2d_texOff(vec2(-2.0, 1.0));
    r += dot(vec4(-0.028254369, -0.0099779516, -0.0060174693, 0.024892984), max(t3, 0.0));
    r += dot(vec4(-0.034885745, -0.0043920982, -0.0014823838, 0.1042686), max(-t3, 0.0));
    vec4 t4 = lite_conv2d_texOff(vec2(-2.0, 2.0));
    r += dot(vec4(0.013139718, -0.027003769, 0.016104123, -0.020553473), max(t4, 0.0));
    r += dot(vec4(0.014097013, 0.02318752, -0.005717692, -0.0065437127), max(-t4, 0.0));
    vec4 t5 = lite_conv2d_texOff(vec2(-1.0, -2.0));
    r += dot(vec4(-0.0063592331, 0.0023396406, 0.077997811, -0.01454193), max(t5, 0.0));
    r += dot(vec4(0.0018850025, 0.059265357, -0.017785976, -0.026317758), max(-t5, 0.0));
    vec4 t6 = lite_conv2d_texOff(vec2(-1.0, -1.0));
    r += dot(vec4(0.045922127, 0.0075371475, -0.11569444, 0.042826664), max(t6, 0.0));
    r += dot(vec4(-0.0030432178, -0.023814913, 0.0095433714, -0.086349368), max(-t6, 0.0));
    vec4 t7 = lite_conv2d_texOff(vec2(-1.0, 0.0));
    r += dot(vec4(0.053975407, -0.032076165, -0.078550398, -0.0028324367), max(t7, 0.0));
    r += dot(vec4(0.07609161, 0.0073495167, -0.030837987, -0.078726828), max(-t7, 0.0));
    vec4 t8 = lite_conv2d_texOff(vec2(-1.0, 1.0));
    r += dot(vec4(0.017061129, 0.016321978, -0.096316531, 0.023378182), max(t8, 0.0));
    r += dot(vec4(0.036887113, -0.02548039, 0.07814727, -0.20008241), max(-t8, 0.0));
    vec4 t9 = lite_conv2d_texOff(vec2(-1.0, 2.0));
    r += dot(vec4(-0.0090778228, 0.0086673331, -0.004965852, 0.0044304268), max(t9, 0.0));
    r += dot(vec4(-0.028703289, 0.028534653, -0.014037365, 0.047427088), max(-t9, 0.0));
    vec4 t10 = lite_conv2d_texOff(vec2(0.0, -2.0));
    r += dot(vec4(0.026742673, -0.015801469, -0.0047322218, -0.049352344), max(t10, 0.0));
    r += dot(vec4(-0.0041502537, 0.018100429, -0.00070475886, 0.034368999), max(-t10, 0.0));
    vec4 t11 = lite_conv2d_texOff(vec2(0.0, -1.0));
    r += dot(vec4(-0.054163169, -0.0058638393, -0.14055094, -0.013835344), max(t11, 0.0));
    r += dot(vec4(-0.04350584, -0.070636556, 0.0029927366, 0.15422875), max(-t11, 0.0));
    vec4 t12 = lite_conv2d_texOff(vec2(0.0, 0.0));
    r += dot(vec4(0.0098999422, -0.050941564, 0.091499463, 0.020625785), max(t12, 0.0));
    r += dot(vec4(0.061753038, -0.00094843638, -0.01495597, 0.091658965), max(-t12, 0.0));
    vec4 t13 = lite_conv2d_texOff(vec2(0.0, 1.0));
    r += dot(vec4(-0.00027979346, -0.014575364, 0.06202599, -0.021290803), max(t13, 0.0));
    r += dot(vec4(0.047150798, 0.01205525, 0.055775877, -0.2109012), max(-t13, 0.0));
    vec4 t14 = lite_conv2d_texOff(vec2(0.0, 2.0));
    r += dot(vec4(-0.01831604, -0.00082905038, -0.0074753193, -0.012890312), max(t14, 0.0));
    r += dot(vec4(-0.018322855, 0.059803624, -0.03514858, 0.026109427), max(-t14, 0.0));
    vec4 t15 = lite_conv2d_texOff(vec2(1.0, -2.0));
    r += dot(vec4(0.041801255, -0.017309399, 0.047890373, 0.058232773), max(t15, 0.0));
    r += dot(vec4(-0.0084342901, 0.013493724, -0.0052786069, -0.086296901), max(-t15, 0.0));
    vec4 t16 = lite_conv2d_texOff(vec2(1.0, -1.0));
    r += dot(vec4(-0.003405465, 0.0024264751, -0.021392433, 0.067391783), max(t16, 0.0));
    r += dot(vec4(-0.155561, -0.012951349, -0.022562619, 0.078614429), max(-t16, 0.0));
    vec4 t17 = lite_conv2d_texOff(vec2(1.0, 0.0));
    r += dot(vec4(0.022658478, 0.0047149714, 0.048777703, 0.0099922782), max(t17, 0.0));
    r += dot(vec4(-0.11552506, -0.038496997, 0.053012982, 0.054641247), max(-t17, 0.0));
    vec4 t18 = lite_conv2d_texOff(vec2(1.0, 1.0));
    r += dot(vec4(-0.009575611, -0.005949778, 0.044395976, 0.0087818392), max(t18, 0.0));
    r += dot(vec4(0.01724777, -0.016225263, 0.05336215, -0.035710074), max(-t18, 0.0));
    vec4 t19 = lite_conv2d_texOff(vec2(1.0, 2.0));
    r += dot(vec4(0.0042355782, 0.0093815159, -0.0089963935, 0.010815096), max(t19, 0.0));
    r += dot(vec4(0.007990553, -0.022026276, -0.012704783, 0.045491759), max(-t19, 0.0));
    vec4 t20 = lite_conv2d_texOff(vec2(2.0, -2.0));
    r += dot(vec4(0.009170128, -0.0021460131, 0.0020722048, 0.00059156958), max(t20, 0.0));
    r += dot(vec4(0.03508367, -0.015776312, 0.010064356, 0.0061985985), max(-t20, 0.0));
    vec4 t21 = lite_conv2d_texOff(vec2(2.0, -1.0));
    r += dot(vec4(-0.0021360293, 0.0056936149, -0.0097504389, -0.02931807), max(t21, 0.0));
    r += dot(vec4(0.049035344, -0.017785443, -0.012141502, -0.055757951), max(-t21, 0.0));
    vec4 t22 = lite_conv2d_texOff(vec2(2.0, 0.0));
    r += dot(vec4(-0.045769218, -0.014229517, 0.041500796, -0.035703406), max(t22, 0.0));
    r += dot(vec4(0.041219842, 0.016104244, -0.070636503, -0.024308791), max(-t22, 0.0));
    vec4 t23 = lite_conv2d_texOff(vec2(2.0, 1.0));
    r += dot(vec4(-0.0076519889, -0.026047247, -0.0072346465, 0.01051629), max(t23, 0.0));
    r += dot(vec4(0.036826473, 0.032596964, -0.027973808, 0.034219101), max(-t23, 0.0));
    vec4 t24 = lite_conv2d_texOff(vec2(2.0, 2.0));
    r += dot(vec4(0.004285214, 0.0080704186, -0.01167152, 0.0045969011), max(t24, 0.0));
    r += dot(vec4(-0.0080982661, 0.0019928461, -0.0091494462, 0.01129815), max(-t24, 0.0));
    vec3 result = vec3(r);
    result += vec3(0.00088379666, 0.0014362329, 0.00067306776);
    return vec4(result + MAIN_tex(MAIN_pos).rgb, 1.0);
}
