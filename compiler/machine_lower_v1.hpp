#pragma once
#include "compiler/call_native.hpp"
#include "compiler/source_utf8.hpp"
#include "shared/state_machine_v1/typed.hpp"

namespace oresforge {
// The accepted path is total and pure. All fields are scalar
// parameters. After ownership checking the only observable value is a slot.
inline calls::Module lower_machine_v1(std::string_view source_text) {
  source::validate_utf8(source_text);
  const auto ir = atto::state_machine_v1::ProgramParser(source_text).parse();
  std::string code = "fnc main(";
  for (std::size_t i=0; i<ir.parameters.size(); ++i) {
    if (i) code += ",";
    code += "arg"+std::to_string(i)+":int";
  }
  code += "):int{return ";
  if (ir.condition != atto::state_machine_v1::no_owner)
    code += "arg"+std::to_string(ir.condition)+" eq 0 ? arg"+std::to_string(ir.result_parameter)
          + " : arg"+std::to_string(ir.else_result);
  else code += "arg"+std::to_string(ir.result_parameter);
  code += ";}";
  auto module = calls::parse(code);
  calls::verify(module);
  return module;
}
}
