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
// Lumia Ultra Lite: 1 pass, per-pixel MLP on the 3x3 neighbourhood (27->4, CReLU, 8->3), residual. 132 MACs/pixel.

//!DESC Anime4K-UltraLite-Restore-(Lumia)-1pass
//!HOOK MAIN
//!BIND MAIN
//!SAVE MAIN
//!WIDTH MAIN.w
//!HEIGHT MAIN.h
#define go_0(x_off, y_off) (MAIN_texOff(vec2(x_off, y_off)))
vec4 hook() {
    vec4 hid = mat3x4(0.1056248, 0.033082832, 0.12671652, 0.087867938, 0.051529426, -0.019685233, -0.0043431786, 0.14624983, -0.068607219, -0.18430574, 0.084133968, 0.057927195) * go_0(-1.0, -1.0).rgb;
    hid += mat3x4(-0.087778024, -0.12238435, -0.12941545, 0.0094239386, 0.086413622, -0.060395122, 0.015393496, 0.12445252, 0.0037487422, -0.03486608, -0.15609857, -0.0070207808) * go_0(-1.0, 0.0).rgb;
    hid += mat3x4(-0.15040304, -0.030781351, -0.013401772, 0.12485746, -0.033493299, -0.062851816, 0.12732036, 0.013584423, -0.0081820656, 0.10544876, 0.17092827, 0.060690407) * go_0(-1.0, 1.0).rgb;
    hid += mat3x4(0.10360146, 0.12188566, 0.15414512, 0.027440183, 0.092112012, 0.058469284, -0.13843536, 0.067223042, 0.2299553, -0.014877637, 0.025605869, 0.10387459) * go_0(0.0, -1.0).rgb;
    hid += mat3x4(0.049233291, 0.048107419, -0.31391367, 0.034591869, 0.17858994, 0.0038411957, -0.022626784, 0.15326095, 0.036621504, -0.11545882, -0.13090953, 0.025253559) * go_0(0.0, 0.0).rgb;
    hid += mat3x4(-0.084476747, -0.19808227, -0.015427751, -0.12681164, -0.094498768, -0.11955522, -0.20352189, -0.18773676, -0.014603538, -0.15065649, -0.15050101, -0.20651229) * go_0(0.0, 1.0).rgb;
    hid += mat3x4(-0.1038027, -0.013843737, 0.10307702, -0.039821859, -0.23400255, 0.12377846, 0.015464508, 0.076287858, -0.13130906, 0.10796523, 0.019551905, 0.029627286) * go_0(1.0, -1.0).rgb;
    hid += mat3x4(0.17074679, 0.089362681, -0.19549255, 0.17146881, -0.12079203, 0.0077085993, -0.16693245, 0.0009987636, 0.097580835, 0.24966037, -0.0036437255, -0.051519182) * go_0(1.0, 0.0).rgb;
    hid += mat3x4(-0.080458999, 0.0082428139, 0.20452593, -0.22635517, -0.13646719, -0.010338804, 0.16780576, -0.22443135, -0.1283852, 0.038585596, 0.15659876, -0.023774376) * go_0(1.0, 1.0).rgb;
    hid += vec4(0.21470156, 0.14409208, 0.21726349, -0.19334444);
    vec3 result = mat4x3(0.12342943, 0.14086525, 0.093589477, 0.03698343, 0.035153691, 0.035722502, -0.22338961, -0.24919233, -0.17766775, 0.10556682, 0.084752776, 0.092979394) * max(hid, 0.0);
    result += mat4x3(0.045540981, 0.02889966, 0.053056877, 0.16578205, 0.14673163, 0.1321463, -0.036633234, 0.0038286659, -0.050251529, 0.095182493, 0.10450385, 0.07733614) * max(-hid, 0.0);
    result += vec3(-0.002572851, -0.0020581507, -0.0025269268);
    return vec4(result + MAIN_tex(MAIN_pos).rgb, 1.0);
}
