package eu.kanade.tachiyomi.ui.player.utils

import android.content.Context
import java.io.File
import java.io.FileOutputStream

/**
 * Anime4K Manager
 * Manages GLSL shaders for real-time anime upscaling
 */
class Anime4KManager(private val context: Context) {

    companion object {
        private const val SHADER_DIR = "shaders"

        // Fuerza con que AniZen Lite levanta las sombras en escenas oscuras (noche).
        // 0.0 = apagado, 1.4 = suave, 1.8 = normal, 2.4 = fuerte. De dia no cambia nada.
        private const val NIGHT_LIFT = "1.80"

        // Parametros de AniZen Lite por nivel (Suave ~1/3-1/2 del efecto de Fuerte, Medio ~2/3; el costo en la GPU
        // es el mismo de antes porque WIDE y AA no cambian):
        // WIDE, STEEP, DARK, MAXD, BLACK, THICK, AA, AAAMT, FLAT, SAT, CON, NIGHT
        private fun liteParams(q: Quality): Array<String> = when (q) {
            Quality.FAST -> arrayOf("0", "0.80", "1.25", "0.27", "0.17", "0.37", "0", "0.00", "0.50", "0.10", "0.05", NIGHT_LIFT)
            Quality.BALANCED -> arrayOf("1", "0.95", "1.45", "0.30", "0.25", "0.58", "0", "0.00", "0.70", "0.16", "0.08", NIGHT_LIFT)
            Quality.HIGH -> arrayOf("1", "1.00", "1.70", "0.32", "0.35", "0.78", "1", "0.85", "0.80", "0.22", "0.12", NIGHT_LIFT)
        }

        private fun liteFileName(q: Quality) = "AniZen_Lite_${q.suffix}.glsl"

        // Shader de un solo paso (hook OUTPUT). Se escribe en filesDir/shaders al iniciar.
        private const val LITE_TEMPLATE = """
//!DESC AniZen Lite escena
//!HOOK OUTPUT
//!BIND HOOKED
//!SAVE AZSCENE
//!WIDTH 1
//!HEIGHT 1

// Mide que tan oscura es la escena: promedio de brillo de 256 puntos repartidos.
// Es un solo pixel de salida, casi no cuesta nada.
vec4 hook() {
    float acc = 0.0;
    for (int i = 0; i < 256; i += 4) {
        float fi0 = float(i);
        float fy = floor(fi0 * 0.0625);
        float fr = fract(fy * 0.618);
        float py = (fy + 0.5) * 0.0625;
        float fx0 = fi0 - fy * 16.0;
        // las 4 lecturas salen juntas (misma fila) y se suman en el mismo orden de siempre
        vec3 c0 = HOOKED_tex(vec2(fract((fx0 + fr + 0.25) * 0.0625), py)).rgb;
        vec3 c1 = HOOKED_tex(vec2(fract((fx0 + 1.0 + fr + 0.25) * 0.0625), py)).rgb;
        vec3 c2 = HOOKED_tex(vec2(fract((fx0 + 2.0 + fr + 0.25) * 0.0625), py)).rgb;
        vec3 c3 = HOOKED_tex(vec2(fract((fx0 + 3.0 + fr + 0.25) * 0.0625), py)).rgb;
        acc += min(dot(c0, vec3(0.299, 0.587, 0.114)), 0.5);
        acc += min(dot(c1, vec3(0.299, 0.587, 0.114)), 0.5);
        acc += min(dot(c2, vec3(0.299, 0.587, 0.114)), 0.5);
        acc += min(dot(c3, vec3(0.299, 0.587, 0.114)), 0.5);
    }
    float m = acc * (1.0 / 256.0);
    return vec4(m, m, m, 1.0);
}

//!DESC AniZen Lite
//!HOOK OUTPUT
//!BIND HOOKED
//!BIND AZSCENE

// AniZen Lite: un solo paso, sin redes neuronales.
// 1) Aplana el ruido/bloques dentro de las zonas de color (respeta los bordes).
// 2) Afila los bordes: empuja cada pixel hacia el lado oscuro o claro de su entorno
//    (sin pasarse del maximo/minimo local, asi que no hay halos).
// 3) Suaviza los dientes de sierra a lo largo de los bordes y engrosa un poco las lineas.
// 4) Oscurece los contornos y aviva el color con una curva suave.

#define AZ_WIDE @WIDE@
#define AZ_STEEP @STEEP@
#define AZ_DARK_GAIN @DARK@
#define AZ_MAX_DARK @MAXD@
#define AZ_BLACK @BLACK@
#define AZ_THICK @THICK@
#define AZ_AA @AA@
#define AZ_AA_AMOUNT @AAAMT@
#define AZ_FLATTEN @FLAT@
#define AZ_VIBRANCE @SAT@
#define AZ_CONTRAST @CON@
#define AZ_NIGHT @NIGHT@

float az_luma(vec3 c) {
    return dot(c, vec3(0.299, 0.587, 0.114));
}

vec4 hook() {
    // Que tan oscura es la escena (0 = de dia, 1 = noche cerrada).
    float scene = AZSCENE_tex(vec2(0.5)).r;
    float dark = 1.0 - smoothstep(0.06, 0.30, scene);

    vec4 c0 = HOOKED_tex(HOOKED_pos);
    vec3 cn = HOOKED_texOff(vec2(0.0, -1.0)).rgb;
    vec3 cs = HOOKED_texOff(vec2(0.0, 1.0)).rgb;
    vec3 ce = HOOKED_texOff(vec2(1.0, 0.0)).rgb;
    vec3 cw = HOOKED_texOff(vec2(-1.0, 0.0)).rgb;

    float lc = az_luma(c0.rgb);
    float ln = az_luma(cn);
    float ls = az_luma(cs);
    float le = az_luma(ce);
    float lw = az_luma(cw);

    // 1) Suavizado que respeta bordes: solo mezcla vecinos parecidos.
    float wn = 1.0 - smoothstep(0.015, 0.07, abs(ln - lc));
    float ws = 1.0 - smoothstep(0.015, 0.07, abs(ls - lc));
    float we = 1.0 - smoothstep(0.015, 0.07, abs(le - lc));
    float ww = 1.0 - smoothstep(0.015, 0.07, abs(lw - lc));
    vec3 smoothc = (c0.rgb + wn * cn + ws * cs + we * ce + ww * cw) / (1.0 + wn + ws + we + ww);
    vec3 rgb = mix(c0.rgb, smoothc, AZ_FLATTEN);

#if AZ_AA
    // Antidientes de sierra: promedia a lo largo del borde (nunca a traves de el).
    vec2 grad = vec2(le - lw, ls - ln);
    float glen = length(grad);
    vec2 tdir = vec2(-grad.y, grad.x) / max(glen, 0.001);
    float edgeAmt = smoothstep(0.03, 0.12, glen);
    vec3 ta = HOOKED_texOff(tdir * 1.5).rgb;
    vec3 tb = HOOKED_texOff(tdir * -1.5).rgb;
    vec3 along = (2.0 * rgb + ta + tb) * 0.25;
    rgb = mix(rgb, along, AZ_AA_AMOUNT * edgeAmt);
#endif

    float lf = az_luma(rgb);

    // Entorno: minimo, maximo y media.
    float mn = min(min(min(ln, ls), min(le, lw)), lf);
    float mx = max(max(max(ln, ls), max(le, lw)), lf);
    float avg = (ln + ls + le + lw) * 0.25;
#if AZ_WIDE
    float l2n = az_luma(HOOKED_texOff(vec2(0.0, -2.0)).rgb);
    float l2s = az_luma(HOOKED_texOff(vec2(0.0, 2.0)).rgb);
    float l2e = az_luma(HOOKED_texOff(vec2(2.0, 0.0)).rgb);
    float l2w = az_luma(HOOKED_texOff(vec2(-2.0, 0.0)).rgb);
    mn = min(mn, min(min(l2n, l2s), min(l2e, l2w)));
    mx = max(mx, max(max(l2n, l2s), max(l2e, l2w)));
    // En lineas gruesas el entorno cercano tambien es oscuro: usa el mas claro.
    avg = max(avg, (l2n + l2s + l2e + l2w) * 0.25);
#endif
    float range = mx - mn;

    // Grosor: un pixel pegado a una linea oscura se acerca a ella (la linea se ensancha).
    float nearMin = min(min(ln, ls), min(le, lw));
    float lt = lf - AZ_THICK * smoothstep(0.10, 0.30, lf - nearMin) * max(lf - nearMin, 0.0);

    // 2) Afilado acotado: curva S sobre la posicion del pixel dentro de [mn, mx].
    float s = (lt - mn) / max(range, 0.001);
    float gate = smoothstep(0.05, 0.18, range);
    float sm = s;
    if (gate > 0.0) {
        sm = mix(s, smoothstep(0.22, 0.78, s), AZ_STEEP * gate);
    }
    float target = mn + sm * range;

    // 3) Contornos mas oscuros: los pixeles mas oscuros que su entorno bajan un poco mas.
    float d = min(target - avg, 0.0);
    d *= smoothstep(0.012, 0.045, abs(d));
    target = max(target + max(d * AZ_DARK_GAIN, -AZ_MAX_DARK), 0.0);

    // Lineas bien negras: lo que queda claramente mas oscuro que su entorno baja hacia el negro.
    target *= 1.0 - AZ_BLACK * smoothstep(0.10, 0.30, avg - target);

    // De noche no oscurezcas de mas lo que ya es oscuro (evita aros negros en estrellas y puntos en el pasto).
    if (dark > 0.0) {
        target = max(target, lf * (0.75 * dark));
    }

    if (target < lf) {
        rgb = rgb * (target / max(lf, 0.0005));
    } else {
        rgb = rgb + (target - lf);
    }

    // Vibrance: sube mas la saturacion de los colores apagados.
    float lum = az_luma(rgb);
    float sat = max(rgb.r, max(rgb.g, rgb.b)) - min(rgb.r, min(rgb.g, rgb.b));
    rgb = mix(vec3(lum), rgb, 1.0 + AZ_VIBRANCE * (1.0 - sat));
    rgb = clamp(rgb, 0.0, 1.0);

    // Curva S suave para el contraste. En escenas oscuras no toca las sombras.
    vec3 curve = rgb * rgb * (3.0 - 2.0 * rgb);
    float cwt = 1.0;
    if (dark > 0.0) {
        cwt = mix(1.0, smoothstep(0.12, 0.45, lum), dark);
    }
    rgb = mix(rgb, curve, AZ_CONTRAST * cwt);

    // Noche: levanta las sombras (el negro puro sigue siendo negro) segun lo oscura que sea la escena.
    // Los colores muy saturados (azul) se levantan menos y sin recorte plano.
    if (dark > 0.0) {
        float mxc = max(rgb.r, max(rgb.g, rgb.b));
        float ll = mix(az_luma(rgb), mxc, 0.5);
        float w = 1.0 - ll;
        float inc = mxc * AZ_NIGHT * dark * w * w * w;
        float room = max(0.95 - mxc, 0.0001);
        inc = inc / (1.0 + inc / room);
        rgb *= 1.0 + inc / max(mxc, 0.001);
    }

    return vec4(rgb, c0.a);
}
"""

        // Fuerte: mismo pase de escena, pero el pase principal marca las lineas con un anillo de 8 puntos.
        // Lee la textura las mismas veces que antes (11 por pixel).
        private const val LITE_FUERTE_MAIN = """
//!DESC AniZen Lite
//!HOOK OUTPUT
//!BIND HOOKED
//!BIND AZSCENE

// AniZen Lite: un solo paso, sin redes neuronales.
// 1) Aplana el ruido/bloques dentro de las zonas de color (respeta los bordes).
// 2) Afila los bordes: empuja cada pixel hacia el lado oscuro o claro de su entorno
//    (sin pasarse del maximo/minimo local, asi que no hay halos).
// 3) Suaviza los dientes de sierra a lo largo de los bordes y engrosa un poco las lineas.
// 4) Oscurece los contornos y aviva el color con una curva suave.

#define AZ_LINE 0.95
#define AZ_STEEP 1.00
#define AZ_AA_AMOUNT 0.85
#define AZ_FLATTEN 0.92
#define AZ_VIBRANCE 0.40
#define AZ_CONTRAST 0.28
#define AZ_NIGHT @NIGHT@
#define AZ_R 3.0
#define AZ_WARP 1.10

// Media precision: el doble de rapido en la GPU Mali y el ojo no distingue la diferencia.
precision mediump float;

float az_luma(vec3 c) {
    return dot(c, vec3(0.299, 0.587, 0.114));
}

// Color final: viveza, contraste y luz de noche.
vec3 az_grade(vec3 rgb, float dark) {
    // Vibrance: sube mas la saturacion de los colores apagados.
    float lum = az_luma(rgb);
    float sat = max(rgb.r, max(rgb.g, rgb.b)) - min(rgb.r, min(rgb.g, rgb.b));
    // en los tonos casi blancos sube menos, para no quemar cielos ni luces
    float bright = smoothstep(0.86, 1.0, max(rgb.r, max(rgb.g, rgb.b)));
    rgb = mix(vec3(lum), rgb, 1.0 + AZ_VIBRANCE * (1.0 - 0.6 * dark) * (1.0 - 0.7 * bright) * (1.0 - sat));
    rgb = clamp(rgb, 0.0, 1.0);

    // Curva S suave para el contraste. En escenas oscuras no toca las sombras.
    vec3 curve = rgb * rgb * (3.0 - 2.0 * rgb);
    // El contraste oscurece medios y sombras, casi no aclara (no quema las luces) y de noche se apaga.
    vec3 dlt = curve - rgb;
    rgb += AZ_CONTRAST * (1.0 - dark) * min(dlt, dlt * 0.35);

    // Noche: levanta las sombras (el negro puro sigue siendo negro) segun lo oscura que sea la escena.
    // Los colores muy saturados (azul) se levantan menos y sin recorte plano.
    if (dark > 0.0) {
        float mxc = max(rgb.r, max(rgb.g, rgb.b));
        float ll = mix(az_luma(rgb), mxc, 0.5);
        float w = 1.0 - ll;
        float inc = mxc * AZ_NIGHT * dark * w * w * w;
        float room = max(0.95 - mxc, 0.0001);
        inc *= mix(0.65, 1.0, smoothstep(0.02, 0.13, mxc));
        inc = inc / (1.0 + inc / room);
        rgb *= 1.0 + inc / max(mxc, 0.001);
    }

    return rgb;
}

vec4 hook() {
    float scene = AZSCENE_tex(vec2(0.5)).r;
    float dark = 1.0 - smoothstep(0.06, 0.30, scene);

    vec4 c0 = HOOKED_tex(HOOKED_pos);
    // 4 puntos en cruz. Las diagonales se calculan con ellos (se ve igual y ahorra 4 lecturas).
    vec3 cn = HOOKED_texOff(vec2(0.0, -AZ_R)).rgb;
    vec3 cs = HOOKED_texOff(vec2(0.0, AZ_R)).rgb;
    vec3 ce = HOOKED_texOff(vec2(AZ_R, 0.0)).rgb;
    vec3 cw = HOOKED_texOff(vec2(-AZ_R, 0.0)).rgb;
    float lc = az_luma(c0.rgb);
    float ln = az_luma(cn);
    float ls = az_luma(cs);
    float le = az_luma(ce);
    float lw = az_luma(cw);
    float lnw = 0.5 * (ln + lw);
    float lne = 0.5 * (ln + le);
    float lsw = 0.5 * (ls + lw);
    float lse = 0.5 * (ls + le);

    // Valle: cuanto mas oscuro es el pixel que sus DOS lados en una direccion. Solo da positivo en
    // lineas dibujadas; un cambio de color o un brillo tiene un solo lado mas claro y no se marca.
    vec4 sides = vec4(min(le, lw), min(ln, ls), min(lnw, lse), min(lne, lsw));

    // Direccion del trazo (para suavizar a lo largo y no a traves).
    vec2 grad = vec2(le - lw + 0.7 * (lne + lse - lnw - lsw), ls - ln + 0.7 * (lsw + lse - lnw - lne));
    float glen = length(grad);
    vec4 valley = sides - lc;
    float vmax = max(max(valley.x, valley.y), max(valley.z, valley.w));
    float mn = min(min(min(ln, ls), min(le, lw)), min(min(lnw, lne), min(lsw, lse)));
    float mx = max(max(max(ln, ls), max(le, lw)), max(max(lnw, lne), max(lsw, lse)));
    float edgeAmt = smoothstep(0.03, 0.14, max(glen * 0.5, vmax));

    // Suavizado de ruido en zonas planas (solo mezcla colores parecidos).
    float wn = 1.0 - smoothstep(0.015, 0.07, abs(ln - lc));
    float ws = 1.0 - smoothstep(0.015, 0.07, abs(ls - lc));
    float we = 1.0 - smoothstep(0.015, 0.07, abs(le - lc));
    float ww = 1.0 - smoothstep(0.015, 0.07, abs(lw - lc));
    vec3 smoothc = (c0.rgb + wn * cn + ws * cs + we * ce + ww * cw) / (1.0 + wn + ws + we + ww);
    vec3 rgb = mix(c0.rgb, smoothc, AZ_FLATTEN);

    // Zona lisa (la mayor parte del cuadro): no hay linea ni borde que tocar, asi que se salta todo
    // el trabajo de contornos y solo se limpia el ruido y se aplica el color. El resultado es el mismo.
    float lo = min(lc, min(min(min(ln, ls), min(le, lw)), min(min(lnw, lne), min(lsw, lse))));
    float hi = max(lc, max(max(max(ln, ls), max(le, lw)), max(max(lnw, lne), max(lsw, lse))));
    if (hi - lo < 0.025) {
        float lp = az_luma(rgb);
        float dp = lc - (ln + ls + le + lw + lnw + lne + lsw + lse) * 0.125;
        dp = min(dp, dp * 0.3);
        float tp = max(lp + dp * smoothstep(0.006, 0.025, abs(dp)) * (1.0 - 0.7 * dark), 0.0);
        rgb = tp < lp ? rgb * (tp / max(lp, 0.0005)) : rgb + (tp - lp);
        return vec4(az_grade(rgb, dark), c0.a);
    }

    // Trazos: se suavizan a lo largo (sin dientes de sierra).
    // Bordes de color: la muestra se toma un poco hacia su propio lado, lo que quita el
    // desenfoque del escalado (nitidez tipo HD) sin inventar colores ni crear halos.
    // La mezcla entre los dos casos es gradual, para que no queden puntitos ni parpadeo.
    float flatSide = 1.0 - smoothstep(0.15, 0.55, max(vmax, 0.0) / max(glen, 0.001));
    vec2 gdir = grad / max(glen, 0.001);
    vec2 tdir = vec2(-gdir.y, gdir.x);
    if (vmax > 0.3 * glen) {
        tdir = vmax == valley.x ? vec2(0.0, 1.0) : vmax == valley.y ? vec2(1.0, 0.0)
             : vmax == valley.z ? vec2(0.707, -0.707) : vec2(0.707, 0.707);
    }
    float side = clamp(((lc - mn) / max(mx - mn, 0.001) - 0.5) * 2.0, -1.0, 1.0);
    vec2 warp = gdir * side * AZ_WARP * flatSide * smoothstep(0.08, 0.30, mx - mn);
    if (edgeAmt > 0.0) {
        vec3 ta = HOOKED_texOff(warp + tdir).rgb;
        vec3 tb = HOOKED_texOff(warp - tdir).rgb;
        vec3 pair = (ta + tb) * 0.5;
        vec3 along = mix((rgb + pair) * 0.5, pair, flatSide);
        rgb = mix(rgb, along, edgeAmt * mix(0.75, 1.0, flatSide));
    }
    float lf = az_luma(rgb);

    mn = min(mn, lf);
    mx = max(mx, lf);
    float range = mx - mn;

    // Afilado acotado al minimo/maximo local (sin halos).
    float s = (lf - mn) / max(range, 0.001);
    float gate = smoothstep(0.06, 0.22, range);
    // Grosor: si el lado oscuro es casi negro (contorno o tinta), se ensancha un poco.
    float bias = 0.13 * (1.0 - smoothstep(0.16, 0.42, mn)) * (1.0 - dark);
    float target = mn + mix(s, smoothstep(0.22 + bias, 0.78 + bias, s), AZ_STEEP * gate) * range;

    // Contorno: donde algo oscuro (pelo, ropa, tinta) toca algo mucho mas claro, el borde del lado
    // oscuro se entinta. Los fondos pintados y los brillos no cumplen las dos condiciones.
    float rim = smoothstep(0.36, 0.60, range) * (1.0 - smoothstep(0.30, 0.46, mn))
              * (1.0 - smoothstep(0.34, 0.72, s));
    target *= 1.0 - 0.72 * rim;

    // Lineas: el contraste se mide en proporcion al brillo de alrededor, asi tambien se marcan de noche
    // y no se ensucian las texturas suaves de los fondos claros.
    // Vale tambien el contorno con un lado claro y el otro apenas mas claro (silueta de pelo o ropa).
    vec4 highs = vec4(max(le, lw), max(ln, ls), max(lnw, lse), max(lne, lsw));
    vec4 v4 = max(min((sides - lf - 0.012) * 3.0, (highs - lf) * 0.65), 0.0);
    float v = max(max(v4.x, v4.y), max(v4.z, v4.w));
    float around = (ln + ls + le + lw + lnw + lne + lsw + lse) * 0.125;
    float line = smoothstep(0.035, 0.21, v / (around + 0.10 + 0.13 * dark));
    target *= 1.0 - AZ_LINE * line * (1.0 - 0.55 * dark);

    // Detalle: realza la textura fina (fondos, pelo, ropa) con las mismas lecturas. No toca lineas ni ruido.
    // Aclara mucho menos de lo que oscurece, para no crear bordes blancos.
    float d = min(lc - around, (lc - around) * 0.3);
    float tw = smoothstep(0.006, 0.025, abs(d)) * (1.0 - smoothstep(0.08, 0.20, abs(d)));
    target = max(target + 1.00 * d * tw * (1.0 - smoothstep(0.09, 0.20, range)) * (1.0 - line) * (1.0 - 0.7 * dark), 0.0);

    rgb = target < lf ? rgb * (target / max(lf, 0.0005)) : rgb + (target - lf);
    return vec4(az_grade(rgb, dark), c0.a);
}

precision highp float;
"""
    }

    // Shader quality levels
    enum class Quality(val suffix: String) {
        FAST("S"),
        BALANCED("M"),
        HIGH("L"),
    }

    // Anime4K modes
    enum class Mode {
        OFF,
        LITE, // AniZen Lite: un solo paso, muy ligero
        A,
        B,
        C,
        A_PLUS,
        B_PLUS,
        C_PLUS,
    }

    private var shaderDir: File? = null
    private var isInitialized = false

    /**
     * Initialize: copy shaders from assets to internal storage
     * This must be called and complete successfully before using getShaderChain()
     */
    fun initialize(): Boolean {
        if (isInitialized) {
            return true
        }

        return try {
            // Create shader directory
            shaderDir = File(context.filesDir, SHADER_DIR)
            if (!shaderDir!!.exists()) {
                val created = shaderDir!!.mkdirs()
                if (!created) {
                    return false
                }
            }

            // List and copy all shader files from assets
            val shaderFiles = context.assets.list(SHADER_DIR) ?: emptyArray()

            for (fileName in shaderFiles) {
                if (fileName.endsWith(".glsl")) {
                    copyShaderFromAssets(fileName)
                }
            }

            writeLiteShaders()

            isInitialized = true
            true
        } catch (e: Exception) {
            isInitialized = false
            false
        }
    }

    /**
     * Genera los 3 niveles de AniZen Lite. Siempre se reescriben, asi cualquier ajuste
     * del shader se aplica al actualizar la app (los de Anime4K si se saltan si ya existen).
     */
    private fun writeLiteShaders() {
        for (q in Quality.entries) {
            try {
                var text = LITE_TEMPLATE.trimStart('\n')
                if (q == Quality.HIGH) {
                    // Se conserva el pase de escena y se cambia solo el pase principal.
                    val mainPass = text.indexOf("//!DESC", text.indexOf("//!DESC") + 1)
                    text = text.substring(0, mainPass) + LITE_FUERTE_MAIN.trimStart('\n')
                }
                val values = liteParams(q)
                val names = arrayOf(
                    "@WIDE@", "@STEEP@", "@DARK@", "@MAXD@", "@BLACK@", "@THICK@",
                    "@AA@", "@AAAMT@", "@FLAT@", "@SAT@", "@CON@", "@NIGHT@",
                )
                for (i in names.indices) {
                    text = text.replace(names[i], values[i])
                }
                File(shaderDir, liteFileName(q)).writeText(text)
            } catch (e: Exception) {
                // Si falla, el modo Lite simplemente no se activa.
            }
        }
    }

    private fun copyShaderFromAssets(fileName: String): Boolean {
        val destFile = File(shaderDir, fileName)

        // Skip if file already exists and is valid
        if (destFile.exists() && destFile.length() > 0) {
            return false
        }

        return try {
            context.assets.open("$SHADER_DIR/$fileName").use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output)
                }
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Get shader chain for the specified mode and quality
     * Returns empty string if mode is OFF or initialization failed
     */
    fun getShaderChain(mode: Mode, quality: Quality): String {
        if (mode == Mode.OFF) {
            return ""
        }

        if (!isInitialized) {
            initialize() // Try to initialize if not yet done
        }

        if (shaderDir == null || !shaderDir!!.exists()) {
            return ""
        }

        // AniZen Lite: un solo archivo, sin Clamp_Highlights ni redes neuronales
        if (mode == Mode.LITE) {
            val lite = File(shaderDir, liteFileName(quality))
            return if (lite.exists() && lite.length() > 0) lite.absolutePath else ""
        }

        val shaders = mutableListOf<String>()
        val q = quality.suffix

        // Always add Clamp_Highlights (prevent ringing)
        shaders.add(getShaderPath("Anime4K_Clamp_Highlights.glsl"))

        // Add shaders based on mode
        when (mode) {
            Mode.A -> {
                // Mode A: Restore -> Upscale -> Upscale
                shaders.add(getShaderPath("Anime4K_Restore_CNN_$q.glsl"))
                shaders.add(getShaderPath("Anime4K_Upscale_CNN_x2_$q.glsl"))
                shaders.add(getShaderPath("Anime4K_AutoDownscalePre_x2.glsl"))
                shaders.add(getShaderPath("Anime4K_Upscale_CNN_x2_$q.glsl"))
            }
            Mode.B -> {
                // Mode B: Restore_Soft -> Upscale -> Upscale
                shaders.add(getShaderPath("Anime4K_Restore_CNN_Soft_$q.glsl"))
                shaders.add(getShaderPath("Anime4K_Upscale_CNN_x2_$q.glsl"))
                shaders.add(getShaderPath("Anime4K_AutoDownscalePre_x2.glsl"))
                shaders.add(getShaderPath("Anime4K_Upscale_CNN_x2_$q.glsl"))
            }
            Mode.C -> {
                // Mode C: Upscale_Denoise -> Upscale
                shaders.add(getShaderPath("Anime4K_Upscale_Denoise_CNN_x2_$q.glsl"))
                shaders.add(getShaderPath("Anime4K_AutoDownscalePre_x2.glsl"))
                shaders.add(getShaderPath("Anime4K_Upscale_CNN_x2_$q.glsl"))
            }
            Mode.A_PLUS -> {
                // Mode A+A: Restore -> Upscale -> Restore -> Upscale
                shaders.add(getShaderPath("Anime4K_Restore_CNN_$q.glsl"))
                shaders.add(getShaderPath("Anime4K_Upscale_CNN_x2_$q.glsl"))
                shaders.add(getShaderPath("Anime4K_AutoDownscalePre_x2.glsl"))
                shaders.add(getShaderPath("Anime4K_Restore_CNN_$q.glsl"))
                shaders.add(getShaderPath("Anime4K_Upscale_CNN_x2_$q.glsl"))
            }
            Mode.B_PLUS -> {
                // Mode B+B: Restore_Soft -> Upscale -> Restore_Soft -> Upscale
                shaders.add(getShaderPath("Anime4K_Restore_CNN_Soft_$q.glsl"))
                shaders.add(getShaderPath("Anime4K_Upscale_CNN_x2_$q.glsl"))
                shaders.add(getShaderPath("Anime4K_AutoDownscalePre_x2.glsl"))
                shaders.add(getShaderPath("Anime4K_Restore_CNN_Soft_$q.glsl"))
                shaders.add(getShaderPath("Anime4K_Upscale_CNN_x2_$q.glsl"))
            }
            Mode.C_PLUS -> {
                // Mode C+A: Upscale_Denoise -> Restore -> Upscale
                shaders.add(getShaderPath("Anime4K_Upscale_Denoise_CNN_x2_$q.glsl"))
                shaders.add(getShaderPath("Anime4K_AutoDownscalePre_x2.glsl"))
                shaders.add(getShaderPath("Anime4K_Restore_CNN_$q.glsl"))
                shaders.add(getShaderPath("Anime4K_Upscale_CNN_x2_$q.glsl"))
            }
            Mode.OFF, Mode.LITE -> {}
        }

        // Validate that all shader files exist
        val missingShaders = shaders.filter { path ->
            !File(path).exists()
        }

        if (missingShaders.isNotEmpty()) {
            return ""
        }

        // Join with colon separator
        return shaders.joinToString(":")
    }

    private fun getShaderPath(fileName: String): String {
        return File(shaderDir, fileName).absolutePath
    }
}
