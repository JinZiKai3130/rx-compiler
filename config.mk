# Commands consumed by the online judge (and by scripts/test.py).
# See README-EN.md / README-ZH.md for the command contract.
#
# The judge prepares dependencies for at most 180 s, which is not enough to
# download the Kotlin compiler from Maven Central. The compiler is therefore
# submitted prebuilt under dist/ (built locally with `make dist`):
#   - .rx-oj.toml disables dependency preparation;
#   - BUILD only validates the runtime and creates {runtime};
#   - SEMANTIC runs dist/rxc.jar with its jars from dist/lib/.
#
# Local development can keep using `make compiler` (compiler.mk + kotlinc)
# or `make dist` (pom.xml + Maven). Rerun `make dist` and commit dist/ after
# changing compiler sources.

# Optional build step. {runtime} must be a regular file (an empty one is fine:
# this compiler embeds everything in each generated program).
BUILD = test -f dist/rxc.jar || { echo "dist/rxc.jar missing: run 'make dist' and commit dist/" >&2; exit 1; }; command -v java >/dev/null 2>&1 || { echo "java not found: set Language = Java on rxoj.site" >&2; exit 1; }; : > {runtime}

# Required for semantic tests: exit 0 to accept {source}, 1 to reject it.
SEMANTIC = java -cp 'dist/rxc.jar:dist/lib/*' rx.MainKt --stage semantic {source}

# SEMANTIC, IR and CODEGEN are wired; RUN is ignored by the judge (it always
# runs the generated assembly with its own trusted REIMU), so it stays empty.
#
# IR suite: emit LLVM IR for an accepted {source}; the judge then compiles it
# with its own clang-22 + REIMU (BUILD only validates java + dist/).
IR = java -cp 'dist/rxc.jar:dist/lib/*' rx.MainKt --stage ir {source} -o {output}

# Codegen suite: emit RV32IM assembly ({output} = program.s); the judge runs it
# with its own REIMU and checks IO.
CODEGEN = java -cp 'dist/rxc.jar:dist/lib/*' rx.MainKt --stage codegen {source} -o {output}
# Local only (the judge ignores RUN): --stack=1M is needed by comprehensive-large-frame.
RUN = xmake run -P vendor/REIMU reimu -f {output},{runtime} -o {stdout} -p {profile} --stack=1M 1>&2

