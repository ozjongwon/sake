## Safe Test & Code Refactoring Rules

1. **No fragile shell string/line patching on Clojure/Lisp code.**
   - Do not use `python3` inline scripts, `sed -i`, or line-number slicing to edit Clojure/Lisp files.
   - Read the full target `defn` or `deftest` form first, and replace that whole form cleanly with balanced parentheses. Never rewrite an entire file for a localized refactor.

2. **Lint and delimiter check before running tests.**
   - After every edit to Clojure/Lisp files, run `clj-kondo` (or delimiter/syntax check) *before* running `clojure -M:test`.
   - Fix any syntax, destructuring (`:keys` / `:or`), or invalid reader literal (e.g., `#["..."]` vs `[#"..." ...]`) immediately before invoking Clojure.
   - Run only the single target namespace or test while iterating; avoid running the whole suite until targeted tests pass.

3. **Circuit breaker after 2 failures — inspect contracts and lock spec first.**
   - If the same test or function fails twice in a row after edits, stop patching and stop running tests.
   - Read the actual implementation, schema/destructuring rules, and default/empty-input behavior (`nil`, empty maps/vectors, strict keys) to verify assumptions.
   - If input types or expected formats (such as regex collections or redaction markers) are ambiguous or changing mid-task, confirm/lock the exact contract before editing multiple files.

4. **Factor shared test helpers; isolate only what changes.**
   - Put repeated setup/options into a test helper so each `deftest` shows only the delta under test (inputs, constraints, expected output).
   - Give each pipeline step valid minimal inputs so earlier stages do not mask later stages.
