import { useEffect, useState, type RefObject } from "react";
import { LightMark } from "./AssistantChat";
import { mapSelection, type ArticleSelection } from "./selection";
import styles from "./AskSelection.module.css";

type Props = {
  article: RefObject<HTMLDivElement>;
  source: string;
  onAsk: (selection: ArticleSelection) => void;
};

const blockSelector = "[data-source-start][data-source-end]";

function blockFor(node: Node) {
  return (node instanceof Element ? node : node.parentElement)?.closest<HTMLElement>(blockSelector);
}

type Choice = { range: Range; selection: ArticleSelection; x: number; y: number };

export default function AskSelection({ article, source, onAsk }: Props) {
  const [choice, setChoice] = useState<Choice | null>(null);

  useEffect(() => {
    let frame = 0;
    function update() {
      const root = article.current;
      const selection = window.getSelection();
      if (!root || !selection || selection.isCollapsed || selection.rangeCount !== 1) {
        setChoice(null);
        return;
      }
      const range = selection.getRangeAt(0);
      const start = blockFor(range.startContainer);
      const end = blockFor(range.endContainer);
      if (!start || !end || !root.contains(start) || !root.contains(end)) {
        setChoice(null);
        return;
      }
      const candidate = mapSelection(source, range.toString(), Number(start.dataset.sourceStart), Number(end.dataset.sourceEnd));
      const rects = range.getClientRects();
      const rect = rects[rects.length - 1];
      if (!candidate || !rect || rect.bottom < 0 || rect.top > window.innerHeight) {
        setChoice(null);
        return;
      }
      const x = Math.min(window.innerWidth - 58, Math.max(58, (rect.left + rect.right) / 2));
      const y = rect.bottom + 47 > window.innerHeight ? Math.max(8, rect.top - 44) : rect.bottom + 8;
      setChoice({ selection: candidate, range: range.cloneRange(), x, y });
    }
    function schedule() {
      window.cancelAnimationFrame(frame);
      frame = window.requestAnimationFrame(update);
    }
    function dismiss(event: KeyboardEvent) {
      if (event.key === "Escape") setChoice(null);
    }
    document.addEventListener("selectionchange", schedule);
    document.addEventListener("pointerup", schedule);
    document.addEventListener("keydown", dismiss);
    window.addEventListener("resize", schedule);
    window.addEventListener("scroll", schedule, true);
    schedule();
    return () => {
      window.cancelAnimationFrame(frame);
      document.removeEventListener("selectionchange", schedule);
      document.removeEventListener("pointerup", schedule);
      document.removeEventListener("keydown", dismiss);
      window.removeEventListener("resize", schedule);
      window.removeEventListener("scroll", schedule, true);
    };
  }, [article, source]);

  if (!choice) return null;
  return <button type="button" className={styles.ask}
    style={{ left: choice.x, top: choice.y }}
    onPointerDown={event => event.preventDefault()}
    onClick={() => {
      const selected = window.getSelection();
      if (selected?.rangeCount === 1) {
        const current = selected.getRangeAt(0);
        if (current.compareBoundaryPoints(Range.START_TO_START, choice.range) === 0 &&
            current.compareBoundaryPoints(Range.END_TO_END, choice.range) === 0) selected.removeAllRanges();
      }
      setChoice(null);
      onAsk(choice.selection);
    }}>
    <LightMark />问知光
  </button>;
}
