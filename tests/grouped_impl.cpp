#include "compiler/frontend.hpp"
#include <fstream>
#include <stdexcept>
#include <iterator>
using namespace oresforge;
std::string fixture(std::string name) {
  std::ifstream in("fixtures/grouped-impl-v1/"+name+".atto");
  if (!in) throw std::runtime_error("missing fixture");
  return {std::istreambuf_iterator<char>(in),{}};
}
int main() {
  for(auto id: {"class-local","struct-grouped"}) {
    auto src=fixture(id);
    auto wrong=src;
    wrong.replace(wrong.rfind("reading"),7,"missing");
    try { parse_source(wrong); return 3; } catch(const std::runtime_error&) {}
    for(auto n: {"42","73"}) {
      src.replace(src.find("42"),2,n);
      if(parse_source(src)!=parse_source(std::string("pub fnc main(): int { return ")+n+"; }"))
        return 1;
    }
  }
  for(auto id: {"duplicate-block","missing-owner"}) {
    try { parse_source(fixture(id)); }
    catch(const std::runtime_error&) { continue; }
    return 2;
  }
}
