import { readable } from "./shared";

const SHOWN_LINES = 2000;

/** What changed, in the form of git. */
export function Diff({ text }: { text: string }) {
  const lines = text.split("\n");
  return (
    <pre className="diff" tabIndex={0}>
      {lines.slice(0, SHOWN_LINES).map((line, n) => <span key={n} className={kindOf(line)}>{readable(line) + "\n"}</span>)}
      {lines.length > SHOWN_LINES && `${lines.length - SHOWN_LINES} more lines are not shown`}
    </pre>
  );
}

function kindOf(line: string): string | undefined {
  if (line.startsWith("diff ")) return "file";
  if (line.startsWith("+")) return "added";
  if (line.startsWith("-")) return "removed";
  return undefined;
}
