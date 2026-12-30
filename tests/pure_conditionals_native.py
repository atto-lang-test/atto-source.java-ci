#!/usr/bin/env python3
"""Run unmodified Chapter 27 sources through the x86-64 callable ABI."""
import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory

fixture = json.loads((Path(__file__).parent / "fixtures/pure-conditionals-scalar-v1.json").read_text())
compiler = Path(sys.argv[1]).resolve()
driver = r"""
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <inttypes.h>
struct outcome { int64_t value; uint64_t tag,effect; };
extern void oresforge_entry_effect(struct outcome*, int64_t);
int main(int argc, char **argv) {
  for(int i=1; i<argc; ++i) {
    struct outcome out={0,99,99};
    oresforge_entry_effect(&out, strtoll(argv[i],0,10));
    if(out.effect==65537) puts("checked_overflow");
    else if(out.effect || out.tag) return 1;
    else printf("%" PRId64 "\n",out.value);
  }
  return 0;
}
"""
with TemporaryDirectory() as tmp:
    work = Path(tmp)
    (work / "driver.c").write_text(driver)
    def compile_guest(source):
        (work / "guest.atto").write_text(source)
        return subprocess.run([compiler,"emit-call-asm","x86_64","guest.atto"],
                              cwd=work,capture_output=True,text=True,timeout=15)

    def run(source, inputs, expected):
        result = compile_guest(source)
        assert result.returncode == 0 and result.stdout, (source,result.stderr)
        (work / "guest.s").write_text(result.stdout)
        subprocess.run(["cc","-O2","driver.c","guest.s","-o","guest"],cwd=work,check=True)
        guest = subprocess.run(["./guest",*map(str,inputs)],cwd=work,check=True,
                               capture_output=True,text=True,timeout=10)
        assert guest.stdout.splitlines()==list(map(str,expected)), (source,guest.stdout,expected)

    for case in fixture["cases"]:
        run(case["source"],fixture["inputs"],case["expected"])
    assert len(fixture["cases"])*len(fixture["inputs"])==396
    for marker in ["","do"]:
        run("pub fnc main(int x):int{if x < 0 do return 1; elif x eq 0 do return 2; else "
            +marker+" return 3; fi}",[-1,0,1],[1,2,3])
    run("fnc twice(int x):int{return x*2;} pub fnc main(int x):int{"
        "return if x eq 0 then 42 else const int a = twice(x); twice(a) fi;}",[0,2],[42,8])
    run("pub fnc main(int x):int{return if true then x else 0;}",[7],[7])
    helpers = ("fnc change(int x):int{let int y=x;set y=y+1;return y;}"
               "fnc indirect(int x):int{return change(x);}")
    run(helpers+"pub fnc main(int x):int{if true do return indirect(x); else do return 0; fi}",[2],[3])
    for expr in ["if true then 1 else indirect(x) fi",
                 "if true then 1 elif indirect(x) > 0 then 2 else 0 fi",
                 "if false then change(x); 3 else 1 fi", "true ? 1 : indirect(x)"]:
        result=compile_guest(helpers+"pub fnc main(int x):int{return "+expr+";}")
        assert result.returncode and not result.stdout and "E_IF_EFFECT" in result.stderr, (expr,result)
    for expr in ["if 1 then 2 else 3 fi","if true then 1 elif false then 2 else 3",
                 "if true then const int a = 3; a else a fi","if true then 1 else 2, fi",
                 "if true then 1 else let int y = 1; y fi"]:
        result=compile_guest("pub fnc main(int x):int{return "+expr+";}")
        assert result.returncode and not result.stdout, (expr,result)
    print("396 unmodified guest outcomes, 10 additional executions, 9 rejections passed")
