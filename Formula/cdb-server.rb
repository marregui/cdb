# The latest release's runnable jar, on Homebrew's Java 25. tools/release/formula.sh moves it to a new release.
class CdbServer < Formula
  desc "Columnar SQL database for measurements and events"
  homepage "https://github.com/marregui/cdb"
  url "https://github.com/marregui/cdb/releases/download/v1.13.0/cdb-1.13.0.jar"
  sha256 "5c2f062ca5cb293ba92fc9549ae16cd9df25340c14eef60a9e24847422ad2ad2"
  license "Apache-2.0"

  depends_on "openjdk@25"

  def install
    libexec.install "cdb-#{version}.jar" => "cdb.jar"
    (bin/"cdb-server").write <<~SH
      #!/bin/sh
      exec "#{formula_opt_bin("openjdk@25")}/java" --enable-native-access=ALL-UNNAMED \\
        -cp "#{opt_libexec}/cdb.jar" dev.marregui.cdb.CdbServe "$@"
    SH
  end

  def caveats
    <<~EOS
      The service keeps its data in #{var}/cdb/db and its two secrets in #{var}/cdb/auth.
      It listens on 127.0.0.1: HTTP on port 9000, the PostgreSQL wire on 8812.
    EOS
  end

  service do
    run [opt_bin/"cdb-server", var/"cdb/db", "9000", "--pg-port", "8812", "--auth-dir", var/"cdb/auth"]
    keep_alive true
    log_path var/"log/cdb-server.log"
    error_log_path var/"log/cdb-server.log"
  end

  test do
    port = free_port
    server = spawn bin/"cdb-server", testpath/"db", port.to_s, "--auth-dir", testpath/"auth"
    begin
      url = "http://127.0.0.1:#{port}"
      system "curl", "--silent", "--fail", "--retry", "30", "--retry-connrefused", "--retry-delay", "1",
             "#{url}/ready"
      secret = (testpath/"auth/secret").read.strip
      header = "Authorization: Bearer #{secret}"
      system "curl", "--silent", "--fail", "--header", header, "--data-binary", "weather,city=Oslo temp=3.5",
             "#{url}/write"
      query = "SELECT city, temp FROM weather"
      answer = shell_output("curl --silent --fail --header '#{header}' --data-binary '#{query}' #{url}/query")
      assert_match '"dataset":[["Oslo",3.5]]', answer
    ensure
      Process.kill "TERM", server
      Process.wait server
    end
  end
end
