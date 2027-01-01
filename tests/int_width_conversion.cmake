# i32 never becomes int without a written conversion.
foreach(var SCALAR CXX ROOT OUT_DIR)
  if(NOT DEFINED ${var})
    message(FATAL_ERROR "missing ${var}")
  endif()
endforeach()
file(REMOVE_RECURSE "${OUT_DIR}")
file(MAKE_DIRECTORY "${OUT_DIR}")

function(rejects code source)
  file(WRITE "${OUT_DIR}/case.atto" "${source}")
  file(REMOVE "${OUT_DIR}/case.cpp")
  execute_process(COMMAND "${SCALAR}" "${OUT_DIR}/case.atto" -o "${OUT_DIR}/case.cpp"
    RESULT_VARIABLE rc OUTPUT_VARIABLE out ERROR_VARIABLE err TIMEOUT 30)
  if(rc STREQUAL "0" OR NOT "${out}${err}" MATCHES "${code}" OR EXISTS "${OUT_DIR}/case.cpp")
    message(FATAL_ERROR "want ${code}, got ${rc} ${out}${err}: ${source}")
  endif()
endfunction()

function(prints want source)
  file(WRITE "${OUT_DIR}/case.atto" "${source}")
  execute_process(COMMAND "${SCALAR}" "${OUT_DIR}/case.atto" -o "${OUT_DIR}/case.cpp"
    RESULT_VARIABLE rc OUTPUT_VARIABLE out ERROR_VARIABLE err TIMEOUT 30)
  if(NOT rc STREQUAL "0")
    message(FATAL_ERROR "rejected: ${out}${err}: ${source}")
  endif()
  execute_process(COMMAND "${CXX}" -std=c++20 -Wall -Wextra -Werror "-I${ROOT}/include"
    "${OUT_DIR}/case.cpp" -o "${OUT_DIR}/case" RESULT_VARIABLE rc ERROR_VARIABLE err)
  if(NOT rc STREQUAL "0")
    message(FATAL_ERROR "generated C++ failed: ${err}")
  endif()
  execute_process(COMMAND "${OUT_DIR}/case" OUTPUT_VARIABLE out ERROR_VARIABLE err TIMEOUT 30)
  if(NOT "${out}${err}" STREQUAL "${want}\n")
    message(FATAL_ERROR "want ${want}, got ${out}${err}: ${source}")
  endif()
endfunction()

set(m "pub fnc main(): int { val i32 a = 7; val int c = 9;")
foreach(body
    "val int b = a; return b;" "return a;" "return a + 1;" "return -a;" "return a & 3;"
    "val int b = c + a;" "return a < c ? 1 : 2;" "return true ? a : c;" "return true ? a : 1;"
    "val b = a; return b;")
  rejects(E_IMPLICIT_WIDENING "${m} ${body} }")
endforeach()
rejects(E_IMPLICIT_WIDENING "fnc f(int x): int { return x; } ${m} return f(a); }")
rejects(E_IMPLICIT_WIDENING "fnc f(i32 x): int { return x; } ${m} return f(a); }")

# Every cast spelling, and a cast argument: 16 + 16 + 7.
prints(39 "fnc f(int x): int { return x; } ${m} val int p = (a as int) + c; val int q = (<int>a) + c; return p + q + f(a::<int>); }")
# i32 stays i32 through literals, arms and bitwise operators. Bitwise and `?:`
# are separate guests because the emitter refuses both in one function.
prints(17 "${m} val i32 t = a + (1 + 2); val i32 v = true ? a : 1; return (t + v) as int; }")
prints(3 "${m} val i32 u = a & 3; return u as int; }")
# The conversion does not retype `x`: its own arithmetic stays 32-bit.
prints(E_I32_OVERFLOW "pub fnc main(): int { val i32 x = 2147483647; val int w = x as int; val y = x + 1; return w; }")
