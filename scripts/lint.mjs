import {pathToFileURL} from 'node:url';
import ts from 'typescript';

// The entry points, Node scripts, browser and React Native use different globals.
// Check syntax and local lint diagnostics without pulling in each other's types.
const options = {
  allowJs: true, checkJs: true, noEmit: true, noResolve: true, noLib: true, types: [],
  target: ts.ScriptTarget.ESNext, module: ts.ModuleKind.ESNext,
  moduleDetection: ts.ModuleDetectionKind.Force, jsx: ts.JsxEmit.Preserve,
  allowUnreachableCode: false, allowUnusedLabels: false, noFallthroughCasesInSwitch: true,
  noUnusedLocals: true, noUnusedParameters: true,
};
const rules = new Set([
  1117, // duplicate object key
  6133, 6138, 6192, 6196, 6198, 6199, // unused variables, imports and parameters
  7027, 7028, 7029, // unreachable code, unused labels, switch fallthrough
  2869, 2871, 2872, 2873, // always/never nullish, always truthy/falsy
]);

export function lint(files) {
  const program = ts.createProgram(files, options);
  return [...program.getSyntacticDiagnostics(), ...program.getSemanticDiagnostics().filter(d => rules.has(d.code))];
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const files = ts.sys.readDirectory('.', ['.ts', '.tsx', '.mts', '.cts', '.js', '.jsx', '.mjs', '.cjs'],
    ['**/*.d.ts'], ['*.*', 'src/**/*', 'runtime/**/*', 'chrome-extension/**/*', 'scripts/**/*']);
  const problems = lint(files);
  if (problems.length) {
    process.stderr.write(ts.formatDiagnostics(problems, ts.createCompilerHost(options)));
    process.exitCode = 1;
  }
}
