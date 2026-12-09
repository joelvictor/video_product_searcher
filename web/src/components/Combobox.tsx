import { Check, ChevronDown } from "lucide-react";
import { useEffect, useId, useMemo, useRef, useState } from "react";

import { Input } from "@/components/ui/input";
import { cn } from "@/lib/utils";

/**
 * Campo de texto com lista suspensa. A lista abre inteira ao focar ou clicar na seta e só filtra depois que a pessoa
 * digita. O valor continua livre: dá para escrever um nome que não está na lista (os modelos mudam e variam por região).
 * Teclado: setas navegam, Enter escolhe, Esc fecha.
 */
export function Combobox({
  id,
  value,
  onChange,
  options,
  placeholder,
  disabled,
}: {
  id: string;
  value: string;
  onChange: (value: string) => void;
  options: string[];
  placeholder?: string;
  disabled?: boolean;
}) {
  const listId = useId();
  const root = useRef<HTMLDivElement>(null);
  const [open, setOpen] = useState(false);
  const [typed, setTyped] = useState(false);
  const [active, setActive] = useState(-1);

  const shown = useMemo(() => {
    const q = value.trim().toLowerCase();
    return typed && q ? options.filter((o) => o.toLowerCase().includes(q)) : options;
  }, [options, value, typed]);

  // fecha ao clicar fora
  useEffect(() => {
    if (!open) return;
    const close = (e: MouseEvent) => {
      if (!root.current?.contains(e.target as Node)) setOpen(false);
    };
    document.addEventListener("mousedown", close);
    return () => document.removeEventListener("mousedown", close);
  }, [open]);

  const choose = (o: string) => {
    onChange(o);
    setTyped(false);
    setOpen(false);
    setActive(-1);
  };

  const onKeyDown = (e: React.KeyboardEvent) => {
    if (e.key === "ArrowDown" || e.key === "ArrowUp") {
      e.preventDefault();
      if (!open) {
        setOpen(true);
        return;
      }
      if (shown.length === 0) return;
      const step = e.key === "ArrowDown" ? 1 : -1;
      setActive((a) => (a + step + shown.length) % shown.length);
    } else if (e.key === "Enter" && open && active >= 0 && shown[active]) {
      e.preventDefault();
      choose(shown[active]);
    } else if (e.key === "Escape" && open) {
      e.stopPropagation();
      setOpen(false);
    }
  };

  return (
    <div ref={root} className="relative min-w-0 flex-1">
      <Input
        id={id}
        role="combobox"
        aria-expanded={open}
        aria-controls={listId}
        aria-autocomplete="list"
        autoComplete="off"
        spellCheck={false}
        disabled={disabled}
        value={value}
        placeholder={placeholder}
        className="pr-9"
        onFocus={() => {
          setTyped(false);
          setOpen(true);
        }}
        onChange={(e) => {
          onChange(e.target.value);
          setTyped(true);
          setOpen(true);
          setActive(-1);
        }}
        onKeyDown={onKeyDown}
      />
      <button
        type="button"
        tabIndex={-1}
        disabled={disabled}
        aria-label={open ? "Fechar lista" : "Abrir lista"}
        onClick={() => {
          setTyped(false);
          setOpen((o) => !o);
        }}
        className="absolute right-1 top-1/2 grid h-7 w-7 -translate-y-1/2 place-items-center rounded-lg text-muted-foreground hover:bg-muted disabled:opacity-50"
      >
        <ChevronDown className={cn("h-4 w-4 transition-transform", open && "rotate-180")} />
      </button>
      {open && (
        <ul
          id={listId}
          role="listbox"
          className="absolute left-0 right-0 z-30 mt-1 max-h-64 overflow-auto rounded-xl border bg-card p-1 shadow-lg"
        >
          {shown.length === 0 && <li className="px-2 py-1.5 text-xs text-muted-foreground">Nenhum modelo na lista: o nome digitado será usado como está.</li>}
          {shown.map((o, i) => (
            <li
              key={o}
              role="option"
              aria-selected={o === value}
              // mousedown (e não click) mantém o foco no campo e evita fechar a lista antes de escolher
              onMouseDown={(e) => {
                e.preventDefault();
                choose(o);
              }}
              onMouseEnter={() => setActive(i)}
              className={cn(
                "flex cursor-pointer items-center justify-between gap-2 rounded-lg px-2 py-1.5 font-mono text-xs",
                i === active && "bg-muted",
                o === value && "text-brand",
              )}
            >
              <span className="truncate">{o}</span>
              {o === value && <Check className="h-3.5 w-3.5 shrink-0" />}
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}
