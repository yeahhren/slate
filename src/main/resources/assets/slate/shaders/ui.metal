#include <metal_stdlib>
using namespace metal;

struct Constants {
    float2 viewSize;
    float2 padding;
    float4 frag[11];
};

struct VertexInput {
    float2 vertex [[attribute(0)]];
    float2 tcoord [[attribute(1)]];
};

struct Varyings {
    float4 position [[position]];
    float2 ftcoord;
    float2 fpos;
};

vertex Varyings vertexMain(VertexInput input [[stage_in]], constant Constants& constants [[buffer(0)]])
{
    Varyings output;
    output.ftcoord = input.tcoord;
    output.fpos = input.vertex;
    output.position = float4(2.0 * input.vertex.x / constants.viewSize.x - 1.0, 1.0 - 2.0 * input.vertex.y / constants.viewSize.y, 0.0, 1.0);
    return output;
}

float2 transformPoint(float4 c0, float4 c1, float4 c2, float2 p)
{
    return c0.xy * p.x + c1.xy * p.y + c2.xy;
}

float roundedRectDistance(float2 pt, float2 ext, float rad)
{
    float2 ext2 = ext - float2(rad, rad);
    float2 d = abs(pt) - ext2;
    return min(max(d.x, d.y), 0.0) + length(max(d, float2(0.0))) - rad;
}

fragment float4 pixelMain(
    Varyings input [[stage_in]],
    constant Constants& constants [[buffer(0)]],
    texture2d<float> source [[texture(0)]],
    sampler sourceSampler [[sampler(0)]])
{
    float4 scissorExt = constants.frag[8];
    float2 sc = abs(transformPoint(constants.frag[0], constants.frag[1], constants.frag[2], input.fpos)) - scissorExt.xy;
    sc = float2(0.5, 0.5) - sc * scissorExt.zw;
    float scissor = clamp(sc.x, 0.0, 1.0) * clamp(sc.y, 0.0, 1.0);

    float strokeMult = constants.frag[10].x;
    float strokeThr = constants.frag[10].y;
    float texType = constants.frag[10].z;
    float kind = constants.frag[10].w;
    float strokeAlpha = min(1.0, (1.0 - abs(input.ftcoord.x * 2.0 - 1.0)) * strokeMult) * min(1.0, input.ftcoord.y);
    if (strokeAlpha < strokeThr) discard_fragment();

    float4 innerCol = constants.frag[6];
    float4 outerCol = constants.frag[7];
    float2 extent = constants.frag[9].xy;
    float4 result = float4(1.0, 1.0, 1.0, 1.0);
    if (kind < 0.5) {
        float2 pt = transformPoint(constants.frag[3], constants.frag[4], constants.frag[5], input.fpos);
        float radius = constants.frag[9].z;
        float feather = constants.frag[9].w;
        float d = clamp((roundedRectDistance(pt, extent, radius) + feather * 0.5) / feather, 0.0, 1.0);
        result = mix(innerCol, outerCol, d) * (strokeAlpha * scissor);
    } else if (kind < 1.5) {
        float2 pt = transformPoint(constants.frag[3], constants.frag[4], constants.frag[5], input.fpos) / extent;
        float4 color = source.sample(sourceSampler, pt);
        if (texType > 0.5 && texType < 1.5) color = float4(color.xyz * color.w, color.w);
        if (texType > 1.5) color = float4(color.x);
        result = color * innerCol * (strokeAlpha * scissor);
    } else if (kind > 2.5) {
        float4 color = source.sample(sourceSampler, input.ftcoord);
        if (texType > 0.5 && texType < 1.5) color = float4(color.xyz * color.w, color.w);
        if (texType > 1.5) color = float4(color.x);
        result = color * scissor * innerCol;
    }
    return result;
}
