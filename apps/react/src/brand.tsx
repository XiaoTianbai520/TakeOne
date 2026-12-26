import logo from "@toonflow/assets/logo.svg";

export function Brand() {
  return <div className="flex items-center gap-2 text-xl font-semibold tracking-tight">
    <img className="size-9 rounded-lg bg-neutral-800 ring-1 ring-neutral-600 p-1" src={logo} alt="" />
    TakeOne
  </div>;
}
