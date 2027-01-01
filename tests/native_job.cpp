// Trusted, fixed-purpose integration fixture. The repository supplies only input.txt.
#include <arpa/inet.h>
#include <sys/socket.h>
#include <unistd.h>
#include <poll.h>
#include <fstream>
#include <cstdlib>
#include <string>

int main() {
    if (getuid()<11000 || !std::ifstream("input.txt") || getenv("QA_DB_PASSWORD")) return 11;
    std::ofstream("native.txt") << "checked by isolated worker\n";
    if (std::system("/usr/bin/git add -- native.txt && /usr/bin/git -c user.name=CI -c user.email=ci@localhost commit -qm checked")) return 12;
    int listener=socket(AF_INET,SOCK_STREAM,0);
    sockaddr_in addr{};
    addr.sin_family=AF_INET;
    addr.sin_port=htons(8123);
    addr.sin_addr.s_addr=htonl(INADDR_LOOPBACK);
    if (listener<0 || bind(listener,reinterpret_cast<sockaddr*>(&addr),sizeof addr) || listen(listener,4)) return 13;
    pollfd p{listener,POLLIN,0};
    if (poll(&p,1,12000)<=0) return 14;
    int connection=accept(listener,nullptr,nullptr);
    char buffer[512];
    auto n=recv(connection,buffer,sizeof buffer,0);
    if (n<=0 || std::string(buffer,n).find("GET /live ")!=0) return 15;
    std::string response="HTTP/1.0 200 OK\r\nContent-Length: 0\r\n\r\n";
    if (send(connection,response.data(),response.size(),0)!=ssize_t(response.size())) return 16;
    close(connection);
    close(listener);
    usleep(250000);
    return 0;
}
