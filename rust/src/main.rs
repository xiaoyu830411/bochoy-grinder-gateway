#[tokio::main]
async fn main() {
    let code = bochoy_gateway::cli::run().await;
    if code != 0 {
        std::process::exit(code);
    }
}
