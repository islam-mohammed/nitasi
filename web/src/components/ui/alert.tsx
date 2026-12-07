import * as React from "react"
import { cva, type VariantProps } from "class-variance-authority"
import { cn } from "cn"

// From shadcn/ui (base-nova), brought to Nitasi's rules. Each variant is a status pair from
// styles.css, with an accent on the reading-start edge as on the sign-in pages: the title and the
// icon in the status colour, the description in ink, both tested for contrast on the soft
// background. The variant alone colours the description, so that no two classes compete.
// A status colour never stands alone: give the alert an icon (put it first) and words. The icon
// sits at the reading start, so it moves to the right in Arabic.
const alertVariants = cva(
  "group/alert relative grid w-full gap-0.5 rounded-lg border px-4 py-3 text-start text-base has-data-[slot=alert-action]:pe-18 has-[>svg]:ps-11 *:[svg]:absolute *:[svg]:start-4 *:[svg]:top-4 *:[svg]:text-current *:[svg:not([class*='size-'])]:size-5",
  {
    variants: {
      variant: {
        default:
          "border-line bg-surface text-ink *:data-[slot=alert-description]:text-muted",
        info: "border-transparent border-s-4 border-s-info bg-info-soft text-info *:data-[slot=alert-description]:text-ink",
        success:
          "border-transparent border-s-4 border-s-success bg-success-soft text-success *:data-[slot=alert-description]:text-ink",
        warning:
          "border-transparent border-s-4 border-s-warning bg-warning-soft text-warning *:data-[slot=alert-description]:text-ink",
        critical:
          "border-transparent border-s-4 border-s-critical bg-critical-soft text-critical *:data-[slot=alert-description]:text-ink",
      },
    },
    defaultVariants: {
      variant: "default",
    },
  }
)

/**
 * A critical alert interrupts a screen reader; any other is read when the reader reaches it, so
 * that a notice on a page does not cut across what the person is doing.
 */
function Alert({
  className,
  variant,
  ...props
}: React.ComponentProps<"div"> & VariantProps<typeof alertVariants>) {
  return (
    <div
      data-slot="alert"
      role={variant === "critical" ? "alert" : "status"}
      className={cn(alertVariants({ variant }), className)}
      {...props}
    />
  )
}

function AlertTitle({ className, ...props }: React.ComponentProps<"div">) {
  return (
    <div
      data-slot="alert-title"
      className={cn(
        "font-medium [&_a]:underline [&_a]:underline-offset-3 [&_a]:hover:text-ink",
        className
      )}
      {...props}
    />
  )
}

function AlertDescription({
  className,
  ...props
}: React.ComponentProps<"div">) {
  return (
    <div
      data-slot="alert-description"
      className={cn(
        "text-base text-balance md:text-pretty [&_a]:underline [&_a]:underline-offset-3 [&_a]:hover:text-ink [&_p:not(:last-child)]:mb-4",
        className
      )}
      {...props}
    />
  )
}

function AlertAction({ className, ...props }: React.ComponentProps<"div">) {
  return (
    <div
      data-slot="alert-action"
      className={cn("absolute top-2 end-2", className)}
      {...props}
    />
  )
}

export { Alert, AlertTitle, AlertDescription, AlertAction }
