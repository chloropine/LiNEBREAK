fn main() {
    println!(
        "cargo:rustc-env=LINEBREAK_TARGET={}",
        std::env::var("TARGET").unwrap()
    );
}
