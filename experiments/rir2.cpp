// Experimental RIR2 build-time emitter. SysV AMD64 raw text for two leaf
// functions. Only the caller's private packed array is read and written.
#include <array>
#include <cstdint>
#include <cstdio>
#include <string_view>
#include <vector>

namespace {
struct Row { char op; unsigned dst,src; };
struct Program {
    unsigned bytes=0;
    std::array<Row,256> rows{};
    unsigned count=0;
};
unsigned decimal(const char* p) {
    if (p[0]<'0'||p[0]>'9'||p[1]<'0'||p[1]>'9') return 100;
    return 10u*(p[0]-'0')+(p[1]-'0');
}
bool parse(Program& program) {
    // One extra byte detects a valid prefix followed by unconsumed data.
    std::array<char,11+6*256+1> input{};
    const auto n=std::fread(input.data(),1,input.size(),stdin);
    if (std::ferror(stdin)||!std::feof(stdin)||n<17||n==input.size()||(n-11)%6) return false;
    const auto* p=input.data();
    if (std::string_view(p,5)!="RIR2 "||p[7]!=' '||p[10]!='\n') return false;
    const auto width=decimal(p+5), slots=decimal(p+8);
    if ((width!=8 && width!=16 && width!=32 && width!=64)||slots<2||slots>16) return false;
    program.bytes=width/8;
    for (std::size_t i=11;i<n;i+=6) {
        const auto d=decimal(p+i+1),s=decimal(p+i+3);
        if (std::string_view("asxw").find(p[i])==std::string_view::npos ||
            p[i+5]!='\n'||d>=slots||s>=slots||d==s) return false;
        program.rows[program.count++]={p[i],d,s};
    }
    return true;
}

using Text=std::vector<std::uint8_t>;
void emit(Text& out,const Program& p,bool reverse) {
    // RDI is the array base. RAX and RCX are caller-saved. No stack edits.
    auto mem=[&](unsigned opcode,unsigned reg,unsigned slot) {
        const unsigned offset=slot*p.bytes; // 0..120, fits positive disp8
        if (p.bytes==2) out.push_back(0x66);
        if (p.bytes==8) out.push_back(0x48);
        out.push_back(opcode+(p.bytes==1?0:1));
        out.push_back((offset?0x47:0x07)|(reg<<3));
        if (offset) out.push_back(offset);
    };
    for(unsigned i=0;i<p.count;i++) {
        const auto [op,d,s]=p.rows[reverse?p.count-1-i:i];
        mem(0x8a,0,s);
        if (op=='w') {
            mem(0x8a,1,d);
            mem(0x88,0,d);
            mem(0x88,1,s);
        } else {
            const unsigned opcode=op=='x'?0x30:((op=='a')!=reverse?0x00:0x28);
            mem(opcode,0,d);
        }
    }
    out.push_back(0xc3);
}
} // namespace

int main(int argc,char**) {
    Program p;
    if (argc!=1 || !parse(p)) return 1;
    Text code;
    code.reserve(32*p.count+2);
    emit(code,p,false);
    emit(code,p,true);
    return std::fwrite(code.data(),1,code.size(),stdout)==code.size() && !std::fflush(stdout)?0:2;
}
