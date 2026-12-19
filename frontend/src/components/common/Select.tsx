import { useEffect, useId, useRef, useState, type KeyboardEvent } from "react";
import { ChevronIcon } from "@/components/icons/Icon";
import styles from "./Select.module.css";

export type Option = { label: string; value: string };

type SelectProps = {
  label: string;
  value: string;
  options: readonly Option[];
  onChange: (value: string) => void;
  className?: string;
};

export default function Select({ label, value, options, onChange, className }: SelectProps) {
  const id = useId();
  const wrapper = useRef<HTMLDivElement>(null);
  const menu = useRef<HTMLDivElement>(null);
  const selected = options.findIndex(option => option.value === value);
  const [active, setActive] = useState<number | null>(null);
  const [above, setAbove] = useState(false);
  const open = active !== null;

  useEffect(() => {
    if (!open) return;
    const closeOutside = (event: PointerEvent) => {
      if (!wrapper.current?.contains(event.target as Node)) setActive(null);
    };
    document.addEventListener("pointerdown", closeOutside);
    return () => document.removeEventListener("pointerdown", closeOutside);
  }, [open]);

  function show(index = Math.max(0, selected)) {
    const rect = wrapper.current!.getBoundingClientRect();
    // Leave space for the fixed navigation on narrow screens.
    const bottom = window.matchMedia("(max-width: 720px)").matches ? 80 : 12;
    const available = window.innerHeight - rect.bottom - bottom;
    setAbove(available < menu.current!.offsetHeight + 8 && rect.top - 80 > available);
    setActive(index);
  }

  function choose(index: number) {
    setActive(null);
    if (options[index] && index !== selected) onChange(options[index].value);
  }

  function keyDown(event: KeyboardEvent<HTMLButtonElement>) {
    switch (event.key) {
      case "ArrowUp":
      case "ArrowDown":
        if (active === null) show();
        else setActive(Math.max(0, Math.min(options.length - 1, active + (event.key === "ArrowDown" ? 1 : -1))));
        break;
      case "Home": show(0); break;
      case "End": show(options.length - 1); break;
      case "Enter":
      case " ":
        if (active === null) show();
        else choose(active);
        break;
      case "Escape": setActive(null); break;
      default: return;
    }
    event.preventDefault();
  }

  return (
    <div ref={wrapper} className={styles.wrapper + (className ? " " + className : "")}>
      <button type="button" role="combobox" className={styles.trigger} disabled={!options.length}
        aria-label={label} aria-controls={id} aria-expanded={open} aria-haspopup="listbox"
        aria-activedescendant={open ? id + "-" + active : undefined}
        onClick={() => open ? setActive(null) : show()} onBlur={() => setActive(null)} onKeyDown={keyDown}>
        {options[selected]?.label ?? "请选择"}
        <ChevronIcon width={15} height={15} strokeWidth={2} aria-hidden />
      </button>
      <div id={id} ref={menu} role="listbox" aria-label={label} aria-hidden={!open}
        data-above={above} className={styles.menu} onMouseDown={event => event.preventDefault()}>
        {options.map((option, index) => (
          <div key={option.value} id={id + "-" + index} role="option" aria-selected={index === selected}
            data-active={index === active} className={styles.option}
            onMouseMove={() => setActive(index)} onClick={() => choose(index)}>
            {option.label}
            {index === selected && (
              <svg width="15" height="15" viewBox="0 0 16 16" fill="none" aria-hidden>
                <path d="m3 8 3.2 3.2L13 4.5" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" />
              </svg>
            )}
          </div>
        ))}
      </div>
    </div>
  );
}
