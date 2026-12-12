import { cn } from "cn"

// From shadcn/ui (base-nova), brought to Nitasi's rules: the placeholder is drawn in `line`, which
// shows on both the canvas and a card, and stands still for those who ask for less motion. It is
// hidden from assistive technology: the screen that shows it says in words that it is loading.
function Skeleton({ className, ...props }: React.ComponentProps<"div">) {
  return (
    <div
      data-slot="skeleton"
      aria-hidden="true"
      className={cn("animate-pulse rounded-md bg-line motion-reduce:animate-none", className)}
      {...props}
    />
  )
}

export { Skeleton }
