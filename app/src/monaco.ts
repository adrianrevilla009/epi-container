/** The editor that VS Code is made of, with the parts that Epi uses. It is large, so only the editor's page loads it. */
import * as monaco from "monaco-editor/editor/editor.api";
import "monaco-editor/features/register.all";
import "monaco-editor/languages/definitions/register.all";
import "monaco-editor/languages/features/json/register";
import EditorWorker from "monaco-editor/editor/editor.worker?worker";
import JsonWorker from "monaco-editor/languages/features/json/json.worker?worker";

self.MonacoEnvironment = {
  getWorker: (_, label) => (label === "json" ? new JsonWorker() : new EditorWorker()),
};

// Files that are named in another way than their language's own.
monaco.languages.register({ id: "ini", extensions: [".toml", ".env", ".conf", ".cfg"], filenames: [".gitconfig", ".npmrc"] });
monaco.languages.register({ id: "json", extensions: [".jsonc", ".webmanifest"] });
monaco.languages.register({ id: "shell", extensions: [".zsh"], filenames: [".bashrc", ".profile", "gradlew", "mvnw"] });

const dark = matchMedia("(prefers-color-scheme: dark)");
const setTheme = () => monaco.editor.setTheme(dark.matches ? "vs-dark" : "vs");
dark.addEventListener("change", setTheme);
setTheme();

export { monaco };
