#pragma once
#include <stdexcept>
#include <string>
#include <vector>

// Opt-in homogeneous two-parameter wide IR. Do not reinterpret scalar i64
// instructions or infer a source type from the host's native integer size.
namespace oresforge::wide {
enum class Type { I128, U128, I256, U256 };
enum class Op { Add, Sub, Mul, Div, Rem };
struct Value {
    Type type;
    unsigned slot;
};
struct Instruction {
    Op op;
    Value lhs, rhs;
};

// Parameters occupy slots 0 and 1. Every instruction appends one result.
// The last slot is the return value. All operations are checked in order.
inline std::string emit_checked_c(Type type, const std::vector<Instruction>& body,
                                  unsigned function_id) {
    unsigned words, sign;
    switch (type) {
    case Type::I128: words = 4; sign = 1; break;
    case Type::U128: words = 4; sign = 0; break;
    case Type::I256: words = 8; sign = 1; break;
    case Type::U256: words = 8; sign = 0; break;
    default: throw std::invalid_argument("unsupported wide type");
    }
    if (body.empty() || body.size() > 32)
        throw std::invalid_argument("invalid wide instruction count");
    const std::string n = std::to_string(words);
    std::string code = "static enum atto_wide_status atto_wide_fn_" +
        std::to_string(function_id) +
        "(uint32_t *out, const uint32_t *v0, const uint32_t *v1) {\n"
        "  if (!out || !v0 || !v1) return ATTO_WIDE_INVALID;\n"
        "  enum atto_wide_status status;\n";
    unsigned next = 2;
    for (const auto& ins : body) {
        if (ins.lhs.type != type || ins.rhs.type != type ||
            ins.lhs.slot >= next || ins.rhs.slot >= next)
            throw std::invalid_argument("mixed wide types or unavailable operand");
        const char* op;
        switch (ins.op) {
        case Op::Add: op = "ATTO_WIDE_ADD"; break;
        case Op::Sub: op = "ATTO_WIDE_SUB"; break;
        case Op::Mul: op = "ATTO_WIDE_MUL"; break;
        case Op::Div: op = "ATTO_WIDE_DIV"; break;
        case Op::Rem: op = "ATTO_WIDE_REM"; break;
        default: throw std::invalid_argument("unsupported wide operation");
        }
        // Only the final helper sees the destination. Earlier failures leave
        // both parameters intact even when either aliases the destination.
        std::string dest = "out";
        if (next != body.size() + 1) {
            dest = "v" + std::to_string(next);
            code += "  uint32_t " + dest + "[" + n + "];\n";
        }
        code += "  status = atto_wide_checked(" + dest + ", v" +
            std::to_string(ins.lhs.slot) + ", v" + std::to_string(ins.rhs.slot) +
            ", " + n + ", " + std::to_string(sign) + ", " + op + ");\n"
            "  if (status != ATTO_WIDE_OK) return status;\n";
        ++next;
    }
    return code + "  return ATTO_WIDE_OK;\n}\n";
}
} // namespace oresforge::wide
