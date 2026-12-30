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
  if (!ir.decisions.empty()) {
    // Every branch has already passed ownership checks. Within one path an
    // immutable input can have only one zero-test outcome. Reuse that fact
    // so repeated guards do not exhaust the native callable AST budget.
    auto lower=[&](auto&& self,std::size_t index,unsigned zero,unsigned nonzero)->std::string {
      const auto& node=ir.decisions.at(index);
      if (node.condition==atto::state_machine_v1::no_owner)
        return "arg"+std::to_string(node.result);
      const auto bit=1u<<node.condition; // scalar ABI has at most four parameters
      if (zero & bit) return self(self,node.zero,zero,nonzero);
      if (nonzero & bit) return self(self,node.nonzero,zero,nonzero);
      return "(arg"+std::to_string(node.condition)+" eq 0 ? "+
             self(self,node.zero,zero|bit,nonzero)+" : "+
             self(self,node.nonzero,zero,nonzero|bit)+")";
    };
    code+=lower(lower,ir.decisions.size()-1,0,0);
  } else if (ir.condition != atto::state_machine_v1::no_owner)
    code += "arg"+std::to_string(ir.condition)+" eq 0 ? arg"+std::to_string(ir.result_parameter)
          + " : arg"+std::to_string(ir.else_result);
  else code += "arg"+std::to_string(ir.result_parameter);
  code += ";}";
  auto module = calls::parse(code);
  calls::verify(module);
  return module;
}
}
