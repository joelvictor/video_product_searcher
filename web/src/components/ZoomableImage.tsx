import { X } from "lucide-react";
import { useEffect, useState, type ImgHTMLAttributes } from "react";
import { createPortal } from "react-dom";

/** Imagem que, ao clicar, abre ampliada sobre a página. Fecha com outro clique, no X ou com Esc. */
export function ZoomableImage({
  src,
  alt = "",
  className,
  wrapperClassName = "",
  ...rest
}: ImgHTMLAttributes<HTMLImageElement> & { src: string; wrapperClassName?: string }) {
  const [open, setOpen] = useState(false);

  useEffect(() => {
    if (!open) return;
    const onKey = (e: KeyboardEvent) => e.key === "Escape" && setOpen(false);
    const previous = document.body.style.overflow;
    document.body.style.overflow = "hidden";
    window.addEventListener("keydown", onKey);
    return () => {
      window.removeEventListener("keydown", onKey);
      document.body.style.overflow = previous;
    };
  }, [open]);

  return (
    <>
      <button
        type="button"
        onClick={() => setOpen(true)}
        aria-label={alt ? `Ampliar imagem: ${alt}` : "Ampliar imagem"}
        className={`block cursor-zoom-in overflow-hidden ${wrapperClassName}`}
      >
        <img src={src} alt={alt} className={className} {...rest} />
      </button>
      {open &&
        createPortal(
          <div
            role="dialog"
            aria-modal="true"
            aria-label={alt || "Imagem ampliada"}
            className="fixed inset-0 z-50 grid cursor-zoom-out place-items-center bg-black/80 p-4"
            onClick={() => setOpen(false)}
          >
            <button
              type="button"
              aria-label="Fechar"
              onClick={() => setOpen(false)}
              className="absolute right-4 top-4 grid h-9 w-9 place-items-center rounded-full bg-black/60 text-white hover:bg-black/80"
            >
              <X className="h-5 w-5" />
            </button>
            <img
              src={src}
              alt={alt}
              referrerPolicy={rest.referrerPolicy}
              // ocupa a tela mesmo quando a imagem é pequena (recortes de vídeo, miniaturas de loja), sem distorcer
              className="h-[88vh] w-[94vw] object-contain"
            />
          </div>,
          document.body,
        )}
    </>
  );
}
