fn main() {
    // The compiler places string constants after this library's own data, and
    // reads where that ends from this export. A small stack keeps every
    // compiled program's memory small.
    println!("cargo:rustc-link-arg=--export=__heap_base");
    println!("cargo:rustc-link-arg=-zstack-size=32768");
}
