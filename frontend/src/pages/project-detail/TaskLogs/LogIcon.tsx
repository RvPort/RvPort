const paths = {
  check: 'M20 6 9 17l-5-5',
  clock: 'M12 7v5l3 2 M21 12a9 9 0 1 1-18 0a9 9 0 1 1 18 0',
  link: 'M10 13a5 5 0 0 0 7.5.5l3-3a5 5 0 0 0-7-7l-1.7 1.7 M14 11a5 5 0 0 0-7.5-.5l-3 3a5 5 0 0 0 7 7l1.5-1.5',
  search: 'M17 10A7 7 0 1 1 3 10a7 7 0 1 1 14 0 M15 15l6 6',
  wrap: 'M3 5h18M3 11h14a4 4 0 0 1 0 8h-3m2-3-3 3 3 3 M3 18h5',
  download: 'M12 3v12m-5-5 5 5 5-5M4 15v5h16v-5',
  reload: 'M20 10a8.2 8.2 0 1 0 0 5 M20 4v6h-6'
}
export default function LogIcon({ name }: { name: keyof typeof paths }) {
  return (
    <svg
      aria-hidden="true"
      width="17"
      height="17"
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.75"
      strokeLinecap="round"
      strokeLinejoin="round"
    >
      <path d={paths[name]} />
    </svg>
  )
}
