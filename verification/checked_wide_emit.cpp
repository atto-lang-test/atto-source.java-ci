#include "codegen/checked_wide.hpp"
#include <iostream>
using namespace oresforge::wide;

int main() {
    const Type t = Type::I128;
    const Instruction add{Op::Add, {t, 0}, {t, 1}};
    auto reject = [](Type type, const std::vector<Instruction>& body) {
        try { (void)emit_checked_c(type, body, 0); }
        catch (const std::invalid_argument&) { return; }
        throw std::logic_error("malformed wide IR accepted");
    };
    reject(t, {});
    reject(t, std::vector<Instruction>(33, add));
    reject(t, {{Op::Add, {t, 0}, {t, 2}}});
    reject(t, {{Op::Div, {Type::U128, 1}, {t, 0}}});
    reject(t, {{static_cast<Op>(99), {t, 1}, {t, 0}}});
    reject(static_cast<Type>(99), {add});

    unsigned id = 0;
    std::string dispatch = "static enum atto_wide_status generated(uint32_t *out, "
        "const uint32_t *a, const uint32_t *b, unsigned n, unsigned sign, unsigned op) {\n";
    for (Type type : {Type::U128, Type::I128, Type::U256, Type::I256}) {
        const unsigned words = type == Type::U128 || type == Type::I128 ? 4 : 8;
        const unsigned sign = type == Type::I128 || type == Type::I256;
        unsigned operation = 0;
        for (Op op : {Op::Add, Op::Sub, Op::Mul, Op::Div, Op::Rem}) {
            std::cout << emit_checked_c(type, {{op, {type, 0}, {type, 1}}}, id);
            dispatch += "  if (n == " + std::to_string(words) + " && sign == " +
                std::to_string(sign) + " && op == " + std::to_string(operation++) +
                ") return atto_wide_fn_" + std::to_string(id++) + "(out,a,b);\n";
        }
    }
    std::cout << dispatch << "  return ATTO_WIDE_INVALID;\n}\n";
    std::cout << emit_checked_c(t, {add, {Op::Div, {t, 2}, {t, 1}}}, 20);
}
