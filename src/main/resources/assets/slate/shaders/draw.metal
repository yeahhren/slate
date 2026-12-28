#include <metal_stdlib>
using namespace metal;

struct VertexInput {
    float4 position [[attribute(0)]];
    float4 color [[attribute(1)]];
};

struct Varyings {
    float4 position [[position]];
    float4 color;
};

vertex Varyings vertexMain(VertexInput input [[stage_in]])
{
    Varyings output;
    output.position = float4(input.position.xy, (input.position.z + input.position.w) * 0.5, input.position.w);
    output.color = input.color;
    return output;
}

fragment float4 pixelMain(Varyings input [[stage_in]])
{
    return input.color;
}
